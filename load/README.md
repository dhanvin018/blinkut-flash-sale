# Load tests (M6)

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
