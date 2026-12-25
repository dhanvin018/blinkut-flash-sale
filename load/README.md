# Load tests (M6)

Three scripts, all with correctness thresholds (k6 exits non-zero on any oversell, double order or 5xx):

| Script | Workload | Proves |
|---|---|---|
| `reserve-hammer.js` | closed: USERS users, one reserve each, all at once | exactly STOCK winners; a winner's retry gets the same hold |
| `flash-sale-flow.js` | closed: reserve → checkout (+ same key again, + a different key) → poll order until final | one order per hold; CONFIRMED ≤ STOCK; **catalog available = STOCK − CONFIRMED** after the events settle |
| `reserve-spike.js` | open: RATE new users per second for DURATION | spike protection: no oversell, no 5xx, 429 + Retry-After when shedding |

All three retry a 429 after `Retry-After` with jitter, like a real app. Results land in `load/results/` (gitignored).

## `reserve-hammer.js`: one hot item, a crowd at once

USERS users (one k6 VU each) reserve the same product at the same store; STOCK units exist. The run
fails (non-zero exit) unless exactly `min(STOCK, USERS)` get a new hold, every winner's retry returns
the same hold (200), and nothing other than 201/200/409 comes back. Latency has its own budget
(`P95_MS`, default 1500) and is reported separately from correctness.

```bash
k6 run load/reserve-hammer.js                                # live, 500 users / 50 units
k6 run -e USERS=1000 -e STOCK=100 -e P95_MS=10000 load/reserve-hammer.js
k6 run -e BASE_URL=http://localhost:8080 load/reserve-hammer.js   # local stack (EVAL_HOOKS_ENABLED=true)
```

Report (stdout and `load/results/*.json`, not committed): `reserved_new`, `oversell`, `undersell`,
`sold_out`, `retry_same_hold`, `error_rate`, `rps`, `reserve_ms` (p50/p95/p99/max), `correctness`, `latency`.

Workload model: **closed** (each user tries once). The Fri spike-protection work needs an **open** model
(`constant-arrival-rate`), where arrivals keep coming whether or not the server keeps up.

## Baseline, 2026-12-22 (live: m7i-flex.large, 2 vCPU, everything on one VM; client: Dhanvin's PC)

| Users / units | Winners | Oversell | Errors | RPS | p50 | p95 | p99 |
|---|---|---|---|---|---|---|---|
| 100 / 10 | 10 | 0 | 0 | 61 | 912 ms | 1161 ms | 1205 ms |
| 300 / 30 | 30 | 0 | 0 | 138 | 1018 ms | 1450 ms | 1530 ms |
| 500 / 50 | 50 | 0 | 0 | 67 | 3218 ms | 3805 ms | 3994 ms |
| 1000 / 100 | 100 | 0 | 0 | 102 | 5350 ms | 7687 ms | 8132 ms |

Every winner's retry returned the same hold. RPS is over the whole run including setup, so it understates
the server rate.

Time breakdown at 500 users: TLS handshake median 490 ms (p95 765 ms, first request per user only);
server wait median 1783 ms, p95 2135 ms. **Latency is queueing on the server, not the network.**

Hypothesis (to verify with server metrics before fixing): every reserve, sold-out ones included, waits
in line for the same stock row lock (a **hot row**), behind a 10-connection pool, on 2 vCPU shared by
Caddy (TLS), gateway, inventory, two Postgres, Redpanda and Redis. By Little's law (L = λW): 500 in
flight / ~1.8 s ≈ 280 reserves/s at the server, so each stock-row transaction holds the lock for ~3.5 ms.
Fixes planned for Fri (ADR 0005): reject sold-out requests before the database (sold-out flag/cache), and
shed load with 429 + Retry-After instead of queueing.

## Day 4, 2026-12-24: what was really slow (live + local, after M5 and M7)

**Full flow, live, 300 users / 100 units:** 100 holds, 100 orders (each checkout retried with the same key
→ same order; a different key → same order), **84 CONFIRMED, 16 FAILED** (mock fails ~20%), 0 stuck,
0 oversell, 0 double orders, 0 5xx, **catalog after = 16 = 100 − 84** (read model consistent).
reserve p95 1.9 s, checkout p95 2.6 s, reserve → final p50 6.8 s (the mock settles in 1-8 s).

**Hammer, live, 1000 users / 100 units:** never oversold (100 winners every run), but p50 4.4-9 s and,
in one run, 364 × 502 + 18 × 500. Not shed: 0 × 429, the waiting room never saw the crowd.

**Measure, don't guess.** The 12-22 hypothesis was the hot stock row. Server metrics (Prometheus, M7) on the
local stack under the same 1000-user crowd said otherwise:

| Hop | Before | After fix |
|---|---|---|
| inventory `/api/cart/reserve`, server time p50 / p95 | 0.19 s / 0.74 s | 0.005 s / 0.27 s |
| gateway → inventory call (mean) | 1.4-2.1 s, 191 × `HTTP connect timed out` | pooled, 0 errors |
| gateway container hits of its memory limit | 861 in one run (512 MiB, heap 75%) | 0 (1 GiB, heap 60%) |
| client: errors / RPS / p50 / p95 | 38-221 × 500 / 125 / 4.8 s / 7.0 s | **0 / 195 / 2.9 s / 3.4 s** |

Cause: the gateway's default JDK HTTP client opened a **new connection per request** to inventory during the
spike; opens queued, the 1 s connect timeout (M5) turned slow opens into 500s, and the buffers for ~2000
open sockets pushed the gateway into its container memory limit. Fix (DECISIONS #105, O22): a pooled,
kept-alive client (Apache HttpClient 5, 200 connections per service, wait ≤ 2 s for one, no automatic
retries), gateway 1 GiB, Tomcat accept backlog 2048, Caddy 128 MiB.

The remaining ~2.6 s locally is before the request reaches the gateway's code (Docker Desktop's port proxy
on Windows; the VM doesn't have one).

### Live, after the fix (PR #25 deployed, 2026-12-24 ~06:20 IST; client: Dhanvin's PC)

| Run | Winners / oversell | Errors | RPS | p50 | p95 | p99 |
|---|---|---|---|---|---|---|
| hammer 1000 / 100, **first run after deploy** (cold JVMs) | 100 / 0 | 4 × 500 | 75 | 4936 ms | 5400 ms | 5469 ms |
| hammer 1000 / 100, warm | 100 / 0 | **0** | 189 | **1689 ms** | **2156 ms** | 2239 ms |
| hammer 500 / 50, warm | 50 / 0 | 0 | 187 | 529 ms | 963 ms | 1106 ms |
| spike: 150 new users/s for 15 s, 300 units (open model) | 300 / 0 | 0 | 141 | 83 ms | 352 ms | 430 ms |
| full flow 300 / 100 | 100 holds → 80 CONFIRMED, 20 FAILED; catalog 20 = 100 − 80 | 0 | 40 | reserve 1176 ms, checkout 2595 ms | reserve 1421 ms, checkout 3542 ms | |

Before → after at 1000 users (warm): p50 4.4-9 s → 1.7 s, p95 6.3-11 s → 2.2 s, 5xx up to 382 → 0.
At 500 users: p95 2.7 s → 0.96 s (baseline 12-22: 3.8 s).

Still visible: the TLS handshake for 1000 new clients (p50 1.0-1.4 s, p95 3.0 s, O2) is now most of what
is left; the first crowd after a deploy hits cold JVMs (O24); checkout is the slowest step in the flow
(p95 3.5 s, O23). The spike at 150/s never needed shedding (0 × 429): the system kept up.

### Live, after the nearest-store PR (#29, 2026-12-25 ~15:15 IST; client: Dhanvin's PC)

PR #29 changed the claim statement shared with the graded reserve, so we checked for a regression. Runs in order, starting
minutes after the deploy. Every run: 0 oversell, 0 errors, 0 × 429.

| # | Run | p50 | p95 |
|---|---|---|---|
| 1 | hammer 500 / 50 (first crowd after the deploy) | 2676 ms | 2837 ms |
| 2 | hammer 500 / 50 | 1726 ms | 2291 ms |
| 3 | hammer 1000 / 100 | 2255 ms | 2729 ms |
| 4 | hammer 500 / 50 | 258 ms | **664 ms** |
| 5 | hammer 500 / 50 | 175 ms | **766 ms** |

No regression: warm p95 is below the 963 ms of 12-24. **The cold start lasts longer than one crowd** (O24): about 2000 users
had gone through before latency settled. Control: 500 users on the catalog, p50 278 ms, p95 396 ms.

Nearest store, live: 30 users on 3 stores x 2 units → 6 holds (2 per store), 24 × 409, a retry returned the same hold; one order
CONFIRMED, and one FAILED payment put its unit back on sale.

### Live, with the deploy warm-up (PR #31, 2026-12-25 ~15:41 IST; client: Dhanvin's PC)

`deploy/warmup.py` ran for 57 s at the end of the deploy (its own p95 1723 → 905 ms over 8 rounds). k6 started right after.

| hammer 500 / 50 after a deploy | Without warm-up (PR #29) | With warm-up (PR #31) |
|---|---|---|
| 1st run p50 / p95 | 2676 / 2837 ms | **1134 / 1257 ms** |
| 2nd run p50 / p95 | 1726 / 2291 ms | **278 / 573 ms** |

0 oversell, 0 errors in all runs. One deploy on each side, so read it as a clear direction, not an exact factor.
