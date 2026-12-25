#!/usr/bin/env python3
"""Chaos test (brief G1): kill a service while orders are in flight, bring it back, prove nothing was lost.

  python chaos/chaos.py up                      build and start a private copy of the system (needs Docker, ~4 GB)
  python chaos/chaos.py run [service ...]       default: inventory-service. "all" = every service below, in turn
  python chaos/chaos.py check <store>           run the final checks again on an earlier run's store
  python chaos/chaos.py down                    remove the private copy and its data

  service: inventory-service | checkout-service | payment-mock | notification-worker | catalog-service |
           redpanda | none (control run, nothing is killed)

One run: 40 customers want 30 units; the winners check out; as soon as the first order is CONFIRMED the
service gets SIGKILL (a crash: no graceful shutdown). It stays down until the waiting work is visible, then it
is started again. The run passes only if
  1. the kill really hit work in flight (something was waiting while the service was down), and
  2. every order ends with its hold, its payment and its one notification agreeing, with no unit oversold.

It only ever talks to the compose project "blinkut-chaos" on this machine: there is no way to aim it at the VM.
"""
import collections
import http.client
import json
import os
import secrets
import subprocess
import sys
import time
import uuid
from concurrent.futures import ThreadPoolExecutor

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
PROJECT = "blinkut-chaos"
HOST, PORT = "127.0.0.1", 18080
USERS, STOCK, PRODUCT = 40, 30, "p1"
MIN_OUTAGE_S = 10
MAX_OUTAGE_S = 30
RECOVERY_LIMIT_S = 200  # the slowest safety net is the 2 min payment timeout; anything longer is a bug
FINAL = {"CONFIRMED", "FAILED", "EXPIRED", "CANCELLED"}
CONSUMERS = ["inventory-service", "checkout-service", "catalog-service", "notification-worker"]

# final order status -> (hold, allowed payment states, the notification the customer must have)
AGREE = {
    "CONFIRMED": ("CONFIRMED", {"SUCCEEDED"}, "OrderConfirmed"),
    "FAILED": ("RELEASED", {"FAILED"}, "OrderFailed"),
    "EXPIRED": ("RELEASED", {"CANCELLED", None}, "OrderExpired"),
    "CANCELLED": ("RELEASED", {"REFUNDED"}, "OrderCancelled"),
}


def is_paid(o):
    return o["status"] == "PAID"


# service -> (what waits while it is down, how to count it)
WAITING = {
    "inventory-service": ("orders paid, unit not confirmed yet", lambda s: sum(map(is_paid, s["orders"]))),
    "redpanda": ("orders paid, event not delivered yet", lambda s: sum(map(is_paid, s["orders"]))),
    "checkout-service": ("payments decided, order doesn't know yet", lambda s: sum(
        o["payment"] in ("SUCCEEDED", "FAILED") and o["status"] == "PAYMENT_PENDING" for o in s["orders"])),
    "payment-mock": ("payments without an outcome", lambda s: sum(o["payment"] == "PENDING" for o in s["orders"])),
    "notification-worker": ("finished orders, customer not told yet", lambda s: sum(
        o["status"] in FINAL and not o["told"] for o in s["orders"])),
    "catalog-service": ("units the catalog copy is behind", lambda s: abs(s["catalog"] - s["available"])),
}
# With these down, orders must still finish: nobody waits for them (async, no call on the order path).
OFF_THE_ORDER_PATH = {"notification-worker", "catalog-service"}


# --- the private copy ------------------------------------------------------------------------------------

def compose(*args, **kwargs):
    # Fresh values for every "up"; set here so a developer's own .env never decides them.
    env = dict(os.environ, TAG="chaos", COMPOSE_PARALLEL_LIMIT="2", POSTGRES_PASSWORD="postgres",
               EVAL_HOOKS_ENABLED="true", JWT_SECRET=secrets.token_hex(32), PAYMENT_WEBHOOK_SECRET=secrets.token_hex(32))
    return subprocess.run(["docker", "compose", "-p", PROJECT, "-f", "docker-compose.yml",
                           "-f", "chaos/docker-compose.chaos.yml", "--profile", "apps", *args],
                          cwd=ROOT, env=env, check=True, **kwargs)


def docker(*args):
    done = subprocess.run(["docker", *args], capture_output=True, text=True, encoding="utf-8")
    if done.returncode:
        raise RuntimeError(f"docker {args[0]}: {done.stderr.strip()}")
    return done.stdout.strip()


def container(service):
    return f"{PROJECT}-{service}-1"


def sql(service, database, query):
    """One JSON value from one of the two databases."""
    return json.loads(docker("exec", container(service), "psql", "-U", "postgres", "-d", database, "-Atc", query))


def call(method, path, body=None, token=None, key=None):
    headers = {"Content-Type": "application/json"}
    if token:
        headers["Authorization"] = "Bearer " + token
    if key:
        headers["Idempotency-Key"] = key
    conn = http.client.HTTPConnection(HOST, PORT, timeout=15)
    try:
        conn.request(method, path, json.dumps(body) if body is not None else None, headers)
        response = conn.getresponse()
        data = response.read()
        return response.status, json.loads(data) if data and response.status < 300 else None
    except (OSError, http.client.HTTPException, ValueError):
        return 0, None
    finally:
        conn.close()


def patiently(*args, **kwargs):
    """429 means "come back in a moment" (ADR 0005): do that, like a real app."""
    for _ in range(10):
        status, body = call(*args, **kwargs)
        if status != 429:
            break
        time.sleep(1)
    return status, body


# --- what is true right now ------------------------------------------------------------------------------

def snapshot(store):
    """Every order of this store with its hold, payment and notifications, plus the stock in both services."""
    with ThreadPoolExecutor(2) as pool:
        main = pool.submit(sql, "postgres", "blinkut", f"""
            SELECT json_build_object(
              'orders', coalesce((SELECT json_agg(json_build_object(
                  'id', o.id, 'status', o.status, 'reservation', o.reservation_id, 'qty', o.qty,
                  'payment', (SELECT p.status FROM payment.payments p WHERE p.order_id = o.id::text),
                  'told', (SELECT coalesce(json_agg(n.kind), '[]') FROM notification.notifications n
                           WHERE n.order_id = o.id)))
                FROM checkout.orders o WHERE o.store_id = '{store}'), '[]'),
              'catalog', coalesce((SELECT available FROM catalog.product_stock WHERE store_id = '{store}'), -1),
              'unsent', (SELECT count(*) FROM checkout.outbox WHERE published_at IS NULL))""")
        stock = pool.submit(sql, "postgres-inventory", "inventory", f"""
            SELECT json_build_object(
              'available', (SELECT available FROM inventory.stock WHERE store_id = '{store}'),
              'holds', coalesce((SELECT json_agg(json_build_object('id', id, 'status', status, 'qty', qty))
                        FROM inventory.reservation WHERE store_id = '{store}'), '[]'),
              'unsent', (SELECT count(*) FROM inventory.outbox WHERE published_at IS NULL))""")
        a, b = main.result(), stock.result()
    return {**a, **b, "unsent": a["unsent"] + b["unsent"]}


def problems(snap, stock=STOCK):
    """Everything that is wrong. Empty = nothing lost, nothing done twice."""
    wrong = []
    holds = {h["id"]: h for h in snap["holds"]}
    held = sum(h["qty"] for h in snap["holds"] if h["status"] == "HELD")
    sold = sum(h["qty"] for h in snap["holds"] if h["status"] == "CONFIRMED")
    if not snap["orders"]:
        wrong.append("no orders")
    if snap["available"] + held + sold != stock:
        wrong.append(f"units don't add up: {snap['available']} free + {held} held + {sold} sold != {stock}")
    if snap["catalog"] != snap["available"]:
        wrong.append(f"catalog shows {snap['catalog']}, inventory has {snap['available']}")
    if snap["unsent"]:
        wrong.append(f"{snap['unsent']} events not published")
    for o in snap["orders"]:
        name = f"order {o['id'][:8]}"
        if o["status"] not in FINAL:
            wrong.append(f"{name} is not finished: {o['status']}")
            continue
        hold, payments, kind = AGREE[o["status"]]
        actual = holds.get(o["reservation"], {}).get("status")
        if actual != hold:
            wrong.append(f"{name} {o['status']} but its hold is {actual}")
        if o["payment"] not in payments:
            wrong.append(f"{name} {o['status']} but its payment is {o['payment']}")
        if kind not in o["told"] or len(o["told"]) != len(set(o["told"])):
            wrong.append(f"{name} {o['status']} but the customer was told {o['told'] or 'nothing'}")
    return wrong


def dead_letters():
    total = 0
    for consumer in CONSUMERS:
        for line in docker("exec", container("redpanda"), "rpk", "topic", "describe", f"{consumer}.dlq", "-p").splitlines():
            cells = line.split()
            if cells and cells[0].isdigit():
                total += int(cells[-1]) - int(cells[-2])
    return total


def counts(snap):
    return ", ".join(f"{n} {s}" for s, n in sorted(collections.Counter(o["status"] for o in snap["orders"]).items()))


# --- one experiment --------------------------------------------------------------------------------------

def buy(user, store, winners):
    """Reserve, then check out twice with the same key, as an app with a shaky connection would."""
    status, body = patiently("POST", "/api/cart/reserve", {"store_id": store, "product_id": PRODUCT, "qty": 1}, user["token"])
    if status != 201:
        return status
    buyer = {"token": user["token"], "key": str(uuid.uuid4()), "body": {"reservation_id": body["reservation_id"]}}
    first, second = checkout(buyer), checkout(buyer)
    if first is None or first != second:
        raise RuntimeError(f"checkout before the kill failed: {first} / {second}")
    winners.append({**buyer, "order": first})
    return status


def checkout(buyer):
    status, body = patiently("POST", "/api/checkout", buyer["body"], buyer["token"], buyer["key"])
    return body["id"] if status in (200, 201) and body else None


def run(target):
    store = f"chaos-{target}-{uuid.uuid4().hex[:8]}"
    began = time.monotonic()

    def say(text):
        print(f"  {time.monotonic() - began:5.1f} s  {text}", flush=True)

    print(f"\n=== {'control run, nothing is killed' if target == 'none' else 'kill ' + target} ({store})", flush=True)
    status, seeded = call("POST", "/api/eval/setup",
                          {"store_id": store, "product_id": PRODUCT, "stock": STOCK, "users": USERS})
    if status != 200:
        print(f"  FAIL  can't seed the store (HTTP {status}); is the copy running? python chaos/chaos.py up")
        return False
    parked = dead_letters()
    failures, winners = [], []
    with ThreadPoolExecutor(USERS) as pool:
        answers = collections.Counter(pool.map(lambda u: buy(u, store, winners), seeded["users"]))
    say(f"{USERS} customers, {STOCK} units: {answers[201]} got one and checked out, {answers[409]} sold out")
    if answers[201] != STOCK or answers[409] != USERS - STOCK:
        failures.append(f"expected {STOCK} winners, answers were {dict(answers)}")

    if target != "none":
        failures += outage(target, store, say)
    back = time.monotonic()
    while True:
        snap = snapshot(store)
        wrong = problems(snap)
        if not wrong or time.monotonic() - back > RECOVERY_LIMIT_S:
            break
        time.sleep(1)
    say(f"{'everything settled' if not wrong else 'NOT settled'} {time.monotonic() - back:.0f} s later: {counts(snap)}")
    failures += wrong

    # A late retry with the old key must still find the old order: no second order, no second charge.
    with ThreadPoolExecutor(10) as pool:
        changed = sum(pool.map(lambda b: checkout(b) != b["order"], winners))
    if changed or len(snapshot(store)["orders"]) != len(winners):
        failures.append(f"{changed} late retries did not return the original order")
    parked = dead_letters() - parked
    if parked:
        failures.append(f"{parked} events were parked as dead letters")

    sold = sum(o["status"] == "CONFIRMED" for o in snap["orders"])
    say(f"sold {sold}, back on sale {snap['available']}, catalog shows {snap['catalog']}, "
        f"late retries {len(winners)}/{len(winners)} same order" if not failures else "checks failed")
    for failure in failures[:15]:
        print(f"  FAIL  {failure}")
    print(f"  {'PASS' if not failures else 'FAIL'}  {target}", flush=True)
    return not failures


def outage(target, store, say):
    """Kill the target mid-flow, wait until work is visibly waiting for it, start it again."""
    failures = []
    label, waiting = WAITING[target]
    while not any(o["status"] == "CONFIRMED" for o in snapshot(store)["orders"]):
        time.sleep(0.1)
    docker("kill", "--signal", "KILL", container(target))
    down = time.monotonic()
    snap = snapshot(store)
    say(f"SIGKILL {target}. Orders: {counts(snap)}")

    browsing = []
    while True:
        browsing.append(call("GET", f"/api/stores/{store}/products")[0])
        snap = snapshot(store)
        out = time.monotonic() - down
        undecided = target != "payment-mock" and any(o["payment"] == "PENDING" for o in snap["orders"])
        busy = target in OFF_THE_ORDER_PATH and any(o["status"] not in FINAL for o in snap["orders"])
        if out > MAX_OUTAGE_S or (out > MIN_OUTAGE_S and not undecided and not busy):
            break
        time.sleep(0.5)
    stuck = waiting(snap)
    say(f"still down after {out:.0f} s. Waiting: {stuck} ({label}). Orders: {counts(snap)}")
    if docker("inspect", "-f", "{{.State.Running}}", container(target)) != "false":
        failures.append(f"{target} came back by itself: the outage was not real")
    if not stuck:
        failures.append("nothing was waiting: the kill missed the flow, so this run proves nothing")
    if busy:
        failures.append(f"orders stopped although {target} is not on the order path")
    if target != "catalog-service":
        served = browsing.count(200)
        say(f"browsing during the outage: {served}/{len(browsing)} answered")
        if served != len(browsing):
            failures.append(f"the catalog went down with {target}: {collections.Counter(browsing)}")
    docker("start", container(target))
    say(f"{target} started again")
    return failures


def up():
    compose("up", "-d", "--build")
    print("waiting for the whole path to answer...", flush=True)
    deadline = time.monotonic() + 240
    while time.monotonic() < deadline:
        if call("POST", "/api/eval/setup", {"store_id": "ready", "product_id": PRODUCT, "stock": 1, "users": 1})[0] == 200:
            break
        time.sleep(2)
    else:
        sys.exit("the copy did not become ready in 4 min: docker compose -p blinkut-chaos logs")
    # Checkout, payment and the consumers start slower than the gateway: one full flow proves they are there.
    if not run("none"):
        sys.exit("the control run failed: fix that before killing anything")


def main():
    action, *names = sys.argv[1:] or ["help"]
    if action == "up" and not names:
        up()
    elif action == "down" and not names:
        compose("down", "--volumes")
    elif action == "check" and len(names) == 1 and all(c.isalnum() or c == "-" for c in names[0]):
        wrong = problems(snapshot(names[0]))
        print("\n".join(["FAIL"] + wrong) if wrong else "PASS")
        sys.exit(bool(wrong))
    elif action == "run" and all(n in {*WAITING, "none", "all"} for n in names):
        targets = list(WAITING) if names == ["all"] else names or ["inventory-service"]
        results = {target: run(target) for target in targets}
        print("\n" + "\n".join(f"{'PASS' if ok else 'FAIL'}  {target}" for target, ok in results.items()))
        sys.exit(not all(results.values()))
    else:
        sys.exit(__doc__)


if __name__ == "__main__":
    main()
