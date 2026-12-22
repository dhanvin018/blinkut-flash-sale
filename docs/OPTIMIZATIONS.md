# Optimization backlog

Performance and capacity issues we have **observed** (or strongly expect), kept separate from features so
none gets lost before the walkthrough ("what breaks first at 10x?"). Add an item as soon as it is seen;
measure before fixing; record the before/after numbers when it is done.

Status: `open` → `measuring` → `planned` (ADR/day) → `done` (with numbers) or `won't fix` (with reason).

| ID | Issue | Evidence | Suspected cause | Candidate fixes | Status |
|---|---|---|---|---|---|
| O1 | Reserve latency grows with the crowd: p95 1.2 s (100 users) → 3.8 s (500) → 7.7 s (1000). Correct throughout (0 oversell). | `load/README.md` baseline, 2026-12-22. At 500 users: server wait p95 2.1 s vs TLS 0.8 s. | **Hot row**: every reserve, sold-out ones too, waits for the same stock row lock in the guarded `UPDATE stock ... WHERE available >= :qty`; sold-out requests also do a wasted INSERT + rollback. Behind a 10-connection pool on 2 shared vCPU. Little's law: ~280 reserves/s ≈ 3.5 ms lock hold each. | 1. Sold-out short-circuit: lock-free read (or cached flag) before the claim; a stale "sold out" only under-sells briefly, the guarded UPDATE still protects against oversell. 2. Shed load: concurrency limit + 429 Retry-After instead of an unbounded queue. 3. Bucketed stock (split one hot row into N rows) if one row's lock rate is the ceiling. 4. Tune pool size only after measuring (more connections on one row = longer lock queue, not more throughput). | open: measure first (pg_stat_activity wait events, Hikari pending, CPU) during a hammer run; fixes planned Fri (ADR 0005) |
| O2 | First request per client pays ~0.5 s (p95 0.8 s) TLS handshake. | Same run: `http_req_tls_handshaking` median 490 ms. | Caddy terminating TLS for hundreds of new connections at once on 2 vCPU shared with everything else, plus client RTT. Partly the test (every VU is a new client), partly real (a flash crowd *is* new clients). | Check Caddy CPU during a run; keep-alive is already on; ECDSA cert (cheaper handshakes); session resumption. Likely `won't fix` for the deadline unless CPU shows Caddy as the bottleneck. | open |
| O3 | Load-test rows accumulate in the prod inventory DB (`hammer-*` stores, expired holds). | Each `reserve-hammer.js` run seeds a new store. | Eval hook by design. | Cleanup endpoint or a one-off SQL via SSM after the load-test days; or reuse a fixed `STORE` per run (re-seed cancels old holds). | open (low) |
