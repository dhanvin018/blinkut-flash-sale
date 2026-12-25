#!/usr/bin/env python3
"""Warm the services up after a deploy (OPTIMIZATIONS O24). Runs ON the VM, standard library only.

The first crowd after a deploy met cold JVMs: 500 users got p95 2.8 s instead of 0.7 s. This sends that
first crowd ourselves: real requests through Caddy and the gateway (TLS, JWT, routing, reserve, checkout,
catalog), until latency stops improving or the budget runs out.

Uses its own stores (warmup-1..N, re-seeded on every deploy), so no real or graded item is touched. Needs
EVAL_HOOKS_ENABLED=true for users and stock; without it, it warms only the catalog path.

Usage: warmup.py <site> [budget seconds]
Never fails a deploy: the caller ignores the exit code.
"""
import http.client
import json
import socket
import ssl
import sys
import time
import uuid
from concurrent.futures import ThreadPoolExecutor

SITE = sys.argv[1]
BUDGET_S = float(sys.argv[2]) if len(sys.argv) > 2 else 60
USERS = 200          # per round: new users, so the per-user rate limit never applies
CONCURRENCY = 40     # enough to exercise pools and queues; this script shares the VM's 2 vCPU
MIN_ROUNDS = 6
MAX_ROUNDS = 30
TLS = ssl.create_default_context()
START = time.monotonic()


def left():
    return BUDGET_S - (time.monotonic() - START)


class Local(http.client.HTTPSConnection):
    """Connects to this machine but checks the certificate for the public name (like curl --resolve)."""

    def connect(self):
        self.sock = TLS.wrap_socket(socket.create_connection(("127.0.0.1", 443), self.timeout),
                                    server_hostname=self.host)


def call(method, path, body=None, token=None, key=None):
    """One request on a new connection, as a new customer would. Returns (status, json or None)."""
    headers = {"Content-Type": "application/json"}
    if token:
        headers["Authorization"] = "Bearer " + token
    if key:
        headers["Idempotency-Key"] = key
    conn = Local(SITE, timeout=10)
    try:
        conn.request(method, path, json.dumps(body) if body is not None else None, headers)
        response = conn.getresponse()
        data = response.read()
        return response.status, json.loads(data) if data and response.status < 300 else None
    except (OSError, http.client.HTTPException, ValueError):
        return 0, None
    finally:
        conn.close()


def customer(user, store, checkout):
    """Reserve (timed), then sometimes check out. The second half of the crowd meets "sold out"."""
    start = time.monotonic()
    status, body = call("POST", "/api/cart/reserve", {"store_id": store, "product_id": "p1", "qty": 1}, user["token"])
    took = time.monotonic() - start
    if checkout and status == 201 and body:
        call("POST", "/api/checkout", {"reservation_id": body["reservation_id"]}, user["token"], str(uuid.uuid4()))
    call("GET", f"/api/stores/{store}/products")
    return status, took


def seed(store):
    """The gateway reports healthy before inventory does: keep trying until the whole path answers."""
    while left() > 0:
        status, body = call("POST", "/api/eval/setup",
                            {"store_id": store, "product_id": "p1", "stock": USERS // 2, "users": USERS})
        if status == 200:
            return body["users"]
        if status in (401, 403, 404):
            return None  # eval hooks are off
        time.sleep(1)
    return []


def main():
    best = None
    steady = 0
    with ThreadPoolExecutor(CONCURRENCY) as pool:
        for n in range(1, MAX_ROUNDS + 1):
            if left() <= 0:
                break
            store = f"warmup-{n}"
            users = seed(store)
            if users is None:
                print("warm-up: eval hooks off, catalog only")
                list(pool.map(lambda _: call("GET", "/api/stores/warmup-1/products"), range(1000)))
                return
            if not users:
                break
            results = list(pool.map(lambda iu: customer(iu[1], store, iu[0] % 20 == 0), enumerate(users)))
            times = sorted(t for _, t in results)
            p95 = times[int(len(times) * 0.95)] * 1000
            bad = sum(1 for s, _ in results if s not in (200, 201, 409, 429))
            print(f"warm-up round {n}: p95 {p95:.0f} ms, unexpected {bad}", flush=True)
            # Done once two rounds in a row are within 10% of the best: no longer getting faster.
            settled = best is not None and p95 >= best * 0.9
            steady = steady + 1 if settled else 0
            best = p95 if best is None else min(best, p95)
            if n >= MIN_ROUNDS and steady >= 2 and bad == 0:
                break
    print(f"warm-up done in {time.monotonic() - START:.0f} s")


if __name__ == "__main__":
    main()
