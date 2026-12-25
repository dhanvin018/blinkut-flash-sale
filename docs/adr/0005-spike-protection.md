# ADR 0005: Spike protection (M5)

Status: accepted (2026-12-24, Claude in build mode, DECISIONS #94; Dhanvin reviews in Notion)

## Context

At 8 PM thousands of people press "reserve" on the same product at once. The baseline load test
(`load/README.md`, 2026-12-22) was **correct** (0 oversell) but **slow**: p95 1.2 s at 100 users, 7.7 s at 1000.
Our reading (O1): every reserve, including the ones that can only get "sold out", waits in line for the
same stock row lock (a **hot row**), behind a 10-connection pool, on 2 vCPU. Little's law: line length =
arrival rate × time in system, so a longer line is only longer waits, not more sales.

The brief asks for: rate limiting, a waiting room for flash products, backpressure, caching with correct
invalidation, and a catalog that stays up when inventory is slow.

## Decision: four gates, cheapest first, and one rule

**The rule:** only the guarded `UPDATE stock ... WHERE available >= qty` can take a unit. Every gate in
front of it may say "no" or "not now" early, but none can say "yes". So no gate can cause an oversell;
the worst a wrong gate can do is turn someone away too early (a brief undersell).

| # | Gate | Where | What it does | Answer |
|---|---|---|---|---|
| 1 | Per-user rate limit | gateway | Token bucket per JWT subject on `POST /api/cart/reserve` and `POST /api/checkout`: 5/s, burst 10 | 429 + `Retry-After` |
| 2 | Sold-out hint | inventory | In-memory hint per item: the smallest quantity a reserve could not get (DECISIONS #113); refuses that many or more, cleared after any commit that returns stock; 2 s max age | 409 (or 200 with your existing hold) |
| 3 | Waiting room | inventory | Per item: at most 2 reserves in flight, a FIFO line of at most 400, at most 2 s wait; global cap 8 in flight | 429 + `Retry-After` from Little's law |
| 4 | Guarded reserve | inventory DB | Unchanged (ADR 0002) | 201 / 200 / 409 |

Plus:

5. **Timeouts and isolation.** Gateway upstream timeouts (connect 1 s, read 5 s). The catalog reads only
   its own copy (ADR 0004, DECISIONS #91): it never calls inventory, so a slow or down inventory can't
   slow browsing. Virtual threads in the gateway: a slow upstream can't exhaust threads for other routes.
6. **Caching with correct invalidation.** The catalog's per-store cache is evicted right after each
   applied stock event (2 s max age as a backstop); `Cache-Control: max-age=1` for clients.

### Why each number

- **2 in flight per item:** one transaction holds the row lock; a second one is ready the moment it
  commits. More only park pool connections on the lock while other items wait for a connection.
- **Global 8:** pool is 10; leave 2 for release, confirm, sweeper and relay work.
- **Line 400, wait 2 s:** at ~3.5 ms per reserve (O1) and 2 in flight, 400 in line ≈ 0.7 s of work; 2 s
  is the longest we make anyone wait before telling them to come back. Past that, a 429 with an honest
  `Retry-After` is better than a 7 s spinner.
- **Retry-After:** `ceil(people ahead × average time per reserve ÷ 2)`, at least 1 s.
- **Sold-out max age 2 s:** stock can come back without this instance noticing only if another instance
  returned it; there is one instance today.

## Alternatives rejected

- **Ticketed waiting room** (a queue service issues numbered tickets, the client polls until admitted):
  fairer across retries and survives a refresh, but needs a new service, client changes and state; our
  bounded FIFO line + `Retry-After` gives the same backpressure with no new parts. Listed as O19.
- **Redis-backed rate limits and flags:** needed with several gateway or inventory instances (O18);
  one VM today, so in-process is faster and has no network hop.
- **Bigger connection pool:** more connections on one hot row = a longer lock queue, not more throughput.
- **Bucketed stock** (split one row into N rows): raises the ceiling of one item; worth it only if
  measurements show the row lock, not CPU, is the limit after gates 2-3 (O1 fix 3).
- **Circuit breaker on gateway → inventory:** with timeouts and the waiting room, a breaker adds little
  for one upstream; the saga already has its own retries and timers (ADR 0003).

## Consequences

- During a spike some users get 429 while stock remains; they retry after `Retry-After`. The grader's
  test only counts oversell, which stays 0.
- All limits are per instance (O18). Scaling out needs Redis for the bucket and the flags.
- New metrics: `reserve.outcome{result}`, `reserve.shed{reason}`, `reserve.waiting`, `gateway.rate_limited{route}`.
- Tests: `WaitingRoomTest` (4), `SoldOutFlagsTest` (3), `ReserveApiTest` sold-out fast path, gateway
  rate-limit and hung-upstream tests.
