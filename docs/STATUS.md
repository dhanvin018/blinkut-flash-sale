# Status

Update this before ending any session (terminal, phone or cloud), in the same PR as the work (CLAUDE.md §1c).

## Handoff
Read this first in a cloud session.
- **Live:** `main` has reserve end to end (PR #8). https://13-234-57-88.sslip.io: `/api/eval/setup`, `/api/cart/reserve` (201/200/409/401) work. Prod `JWT_SECRET` is set (deploy would stop otherwise).
- **Merged:** PRs #9 (k6 hammer), #10 (optimization backlog). **Open:** `feat/ttl-sweeper` (sweeper + lazy expiry + decision log). Observed performance issues → `docs/OPTIMIZATIONS.md`; every decision → `docs/DECISIONS.md`.
- **Dhanvin next:** review the sweeper PR (critical: `ReservationSweeper.sweepBatch`, the lazy-expiry branch in `JdbcReservationService.tryReserve`); design `confirm()` (guarded HELD → CONFIRMED **and** `expires_at > now()`, DECISIONS #37); find the webhook payload format. In a cloud session he may dictate; implementation is his unless he says `build mode`.
- **Day 2 wrap-up done (PC):** Notion concepts page, growth log, sweeper design doc `docs/design/reservation-expiry.md`. Topics covered: test-first concurrency spec; claim-then-act with `INSERT ... ON CONFLICT` on a partial unique index; `setRollbackOnly` (returning a value commits); `UPDATE ... RETURNING` vs SELECT-then-UPDATE; same lock order = no deadlock; `search_path` trap; idempotent no-op vs error; JWT HS256 vs RS256/JWKS; never trust a client-sent identity header; Spring Security `/error` dispatch trap; re-seed trap and re-seed race (lock the row everyone goes through first); force-push avoided by merging; k6 init context runs per VU; correctness as a load-test threshold; closed vs open workload; Little's law and the hot row.

## Done
- 2026-12-23: **`confirm()`** (on `feat/reservation-confirm`, stacked on PR #11): guarded `HELD → CONFIRMED WHERE status='HELD' AND expires_at > now()`, returns a sealed `ConfirmResult` (Confirmed / AlreadyConfirmed / Rejected EXPIRED|RELEASED / NotFound). `ReservationConfirmTest` 7/7 (incl. 50 duplicate confirms → 1 winner, confirm racing release on 100 holds → exactly one wins each). Code by Claude in build mode. Not yet called by anything (saga next). Webhook contract received: body not specified, only `X-Signature`.
- 2026-12-22: **TTL sweeper** (on `feat/ttl-sweeper`): batches of 100, `FOR UPDATE SKIP LOCKED`, one transaction per batch reusing `release()`, releases sorted by item (without it, 4 parallel sweepers deadlock 3/3), every 2 s. **Lazy expiry** in reserve: an expired, unswept hold of the same user is released inline and a new hold claimed. `ReservationSweeperTest` 4/4. Design by Dhanvin, code by Claude (build mode). `docs/DECISIONS.md` started (38 decisions back to Day 1).
- 2026-12-22: **Reserve API live** (PR #8): gateway HS256 JWT → X-User-Id (client value stripped) → inventory; `POST /api/eval/setup`; re-seed sets stock first, then cancels holds (race fixed in the cloud session, test-first). Production requires `JWT_SECRET`. Merged remote branches deleted.
- 2026-12-22: **k6 hammer on the live site:** 100/10, 300/30, 500/50, 1000/100 users/units → exactly STOCK winners, 0 oversell, 0 errors, every retry idempotent. p95 1.2 s → 7.7 s as the crowd grows: server-side queueing (see `load/README.md`).
- 2026-12-22: **Zero oversell on `main`** (PR #4): `reserve` (claim-then-act: INSERT ... ON CONFLICT on the one-HELD-per-user index, then guarded stock decrement, rollback-only when sold out) and `release` (guarded HELD → RELEASED with RETURNING, restock exactly once). Designs by Dhanvin, code by Claude at his request. `ReservationConcurrencyTest` 6/6 (200 threads / 5 units, multi-unit, conservation, idempotent retry, 50 concurrent releases, re-reserve). Not yet reachable over HTTP.
- 2026-12-22: V2 stock + reservation migration (PR #5, reviewed by Dhanvin); explicit connection schema per service (PR #6, latent search_path bug); integration tests on Redpanda (PR #3). All deployed, health UP.
- 2026-12-21: AWS set up (Free plan, $100 credits, ap-south-1, CLI profile `blinkut` on Dhanvin's PC). Private GitHub repo created. ADR drafts 0001, 0003, 0004 written by Claude; ADR 0002 questions written.
- 2026-12-21: AWS VM, security group, IAM role and Elastic IP created; first CI deploy green, health check public over HTTPS.
- 2026-12-21: ADRs 0001-0004 Accepted. 0001: inventory on its own Postgres, rest share pg-main (schema + role each); gateway checks JWT, services trust X-User-Id on the internal network. 0003: orchestration, payment-mock 1-8 s delay / 20% fail / 10% duplicate / max 6 retries, payment timeout 2 min, TTL 5 min, reconciliation before expiry, unique reservation_id. 0004: JSON events, polling relay, replay script; DLQ stretch.
- 2026-12-21: Scaffold: 6 Spring Boot 4.2.1 services (Java 21, virtual threads, JSON logs, Prometheus), Flyway V1 outbox/dedupe tables, schema+role per service, docker-compose (Postgres 16, Redpanda, Redis), Dockerfile, CI (verify + GHCR images). `./mvnw verify` green locally.
- 2026-12-21: Remote repo access from Dhanvin's phone (cloud session in the Claude app): clone, read CI runs, push a branch and open a PR. Merging stays with Dhanvin; no AWS access or secrets in cloud sessions.

## Infrastructure (AWS ap-south-1, Free plan)
- VM `blinkut-vm` i-0261142c3933462db, m7i-flex.large (2 vCPU, 8 GB), Amazon Linux 2023, 30 GB gp3 encrypted, 2 GB swap, IMDSv2 only. Docker 25 + Compose v5 installed. App dir `/opt/blinkut`.
- Public IP (Elastic IP): 13.234.57.88 → **live at https://13-234-57-88.sslip.io** (Let's Encrypt cert; HTTP redirects to HTTPS; :8080 and all infra ports unreachable from outside).
- Security group `blinkut-web-sg`: 80 + 443 only. **No SSH**: access via SSM (role `blinkut-vm-role`, AmazonSSMManagedInstanceCore only).
- Cost: about $2.50/day from the $100 credit.
- Deploy: every push to `main` → CI tests → images to GHCR → `deploy` job (GitHub OIDC → role `blinkut-gha-deploy` → SSM Run Command → `deploy/remote-deploy.sh`). Secrets in SSM Parameter Store `/blinkut/env` and `/blinkut/ghcr-token` (GHCR token expires in ~30 days).
- Memory at idle: 1.6 GB of 7.6 GB used.

## Open PRs
- feat/ttl-sweeper (PR #11): TTL sweeper, lazy expiry on reserve, `docs/DECISIONS.md`, design doc `docs/design/reservation-expiry.md`. Awaiting Dhanvin's review.
- feat/reservation-confirm (PR stacked on #11): `confirm()` + tests. Merge after #11.

## In progress
- Dhanvin: decide the webhook body field names and unknown-order response (404 vs 200); the brief gives only the `X-Signature` scheme.
- Dhanvin: retest drill: duplicate confirm at 10:05:01 after a successful one at 10:04:58.

## Next
- Wed morning (before the saga): Day 2 page practice Q1-Q3 (row-lock waits, the weak spot); review + merge PR #11; confirm() design.
- Before Fri: measure O1 in [docs/OPTIMIZATIONS.md](OPTIMIZATIONS.md) (pg wait events / Hikari pending / CPU during a hammer run) instead of guessing.
- Wed: checkout saga + payment mock + webhook signature + idempotency (ADR 0003).
- Thu (remote, Dhanvin travelling): outbox relay + consumers + catalog read model + replay script (ADR 0004).
- Fri: ADR 0005 (waiting room + rate limits, M5), spike protection (429 + Retry-After), caching.
- Sat: observability + AI ops, k6 load test on the deployment, deploy hardening. Repo public Sat night + ruleset on `main`.
- Sun: docs, OpenAPI, README, walkthrough prep, drill Q7 redo. Deadline 23:59.

## Plan for the week
| Day | Goal |
|---|---|
| Mon 12-21 | Decisions (ADRs), scaffold, local stack running |
| Tue 12-22 | Inventory + eval hook + concurrency test; first deploy to EC2 |
| Wed 12-23 | Checkout saga, payment mock, webhook signature, idempotency |
| Thu 12-24 | Remote: outbox relay, consumers, catalog read model, replay |
| Fri 12-25 | Spike protection (rate limit, waiting room, 429), caching |
| Sat 12-26 | Observability, AI ops MCP server, k6 load test on the deployment; repo public at night |
| Sun 12-27 | Docs, OpenAPI, README, walkthrough prep; submit before 23:59 |

## Session log
- 2026-12-23 (pc): status check (on track but M3-M7 ahead); webhook contract read (signature only, body ours); explained webhook + confirm; confirm drill 1.5/4; built `confirm()` in build mode with tests and mutation checks; DECISIONS #41-#44.
- 2026-12-22 (pc, wrap-up): sweeper design doc, Day 2 Notion concepts page, growth log + weak spot (row-lock waits), DECISIONS #39-40.
- 2026-12-22 (pc, night): merged PR #10. Sweeper design review (Dhanvin's 5 answers → corrected: condition backwards, missing status guard, unbounded; per-batch transaction chosen); build mode for the sweeper; found the reserve dead-hold gap and the two-sweeper deadlock. Started the decision log.
- 2026-12-22 (pc, evening): merged PR #9 on Dhanvin's approval. Started `docs/OPTIMIZATIONS.md` at his request (O1 hot-row latency from the hammer). Drill: why a sold-out reserve waits for the lock: reason right (must not decide on stale data), line wrong (named `claimed.isEmpty()`, the waiting statement is the guarded UPDATE).
- 2026-12-22 (pc, evening): pulled the cloud session's PR #8 fixes, re-ran inventory tests locally (7/7 + 3/3), merged PR #8 on Dhanvin's approval, deploy green, live smoke test OK, deleted 3 merged remote branches. k6 hammer: first run caught a script bug (k6 init code runs per VU → each VU had its own store); fixed; baseline recorded.
- 2026-12-22 (cloud): reviewed PR #8 with Dhanvin; on `feat/reserve-api`, fixed the re-seed race (stock first, then holds; test pushed first and seen failing in CI) and removed the public JWT_SECRET fallback from the production compose file. Maven Central is blocked in the cloud session, so Java tests ran in CI only.
- 2026-12-21 (cloud): reviewed repo activity from the phone, recorded phone access in this file. Docs only.
- 2026-12-22 (pc, later): reserve API + gateway auth + eval hook on feat/reserve-api; found the Spring Security /error trap (validation 400 shown as 401) and the re-seed trap (old holds expiring on top of new stock).
- 2026-12-22 (pc): start-of-day checks green. Merged PRs #3–#6: Redpanda in tests, V2 schema, explicit connection schema (latent search_path bug: tables were found only because DB user name == schema name), guarded reserve + release with the concurrency spec green. Warm-up drill: Q4 mechanism right (missed restock-in-same-tx + phantom stock), Q7 fixes right (missed the failure chain and bucketed stock).

## Learning notes
Daily concepts pages (Notion): [Day 1, 2026-12-21](https://app.notion.com/p/43d80e893b198143ba1afe398ce3f6ea) · [Day 2, 2026-12-22](https://app.notion.com/p/43e80e893b1981e8ba9ff5464c69cc50) (practice questions at the end, concrete timeline format)

- 2026-12-22: claim-then-act for idempotent reserve: INSERT ... ON CONFLICT on the partial unique index first, stock second; sold-out path must setRollbackOnly (returning a value commits). Answered the 'retry #1 rolls back' trap with the right conclusion but no mechanism (ON CONFLICT waits for the other transaction, then inserts). Missed the adjacent case: conflict seen, then the hold vanishes before the SELECT.
- 2026-12-22: release plan: first said 'no row → error' (wrong: idempotent no-op returns false) and 'update then insert' (it's two updates). Learn: UPDATE ... RETURNING instead of SELECT-then-UPDATE; assert the restock changed 1 row.

- 2026-12-22 (pc): concurrent duplicate reserve, second try: 'B waits' right; 'B is aborted if A rolls back' wrong again: A's row vanishes, so B's insert goes in and B tries the stock itself. Same mechanism as EvalPlanQual: wait, then re-check. Third attempt tomorrow.

- 2026-12-22 (pc): 'why does a sold-out reserve wait for the lock?' Reason right: it must not decide on stale data. Line wrong: named `claimed.isEmpty()` (that's the ON CONFLICT branch for an existing hold). The wait is in the guarded `UPDATE stock ... WHERE available >= :qty`: an UPDATE must lock the row to re-check its WHERE on the latest committed version (EvalPlanQual). Follow-up: a lock-free SELECT before it is safe because a stale 'sold out' only under-sells briefly, and a stale 'available' is still caught by the guarded UPDATE.

- 2026-12-22 (pc): sweeper drill in the new concrete format (timeline + fixed answer shape): 1/4. Said checkout's UPDATE 'returns right away since status isn't updated yet' (it blocks on the sweeper's row lock) and '2 rows' (0: EvalPlanQual re-check sees RELEASED, confirm returns false); EXPIRED is a reason, not a status; release restocks. Same root miss as the duplicate-reserve drill (3rd time today): **a write never acts on a locked row; it waits, then re-checks.** Sweeper design: first query condition backwards (`created + ttl > now`), no status guard, unbounded. Good: per-reservation trade-off question, 'max lag ≈ interval', asked for alternatives.

_(cloud sessions add notes here; the PC session moves them into the growth log. Moved up to 2026-12-22.)_
- 2026-12-22 (cloud): re-seed race: an UPDATE doesn't see or wait for another transaction's uncommitted INSERT; take the lock everyone goes through (stock row) before looking at holds; invariant: available + held = seeded. Dhanvin wasn't sure at first, explained in detail. `setRollbackOnly` on the sold-out path: answered correctly. Concurrent duplicate reserve: said B does nothing, and rolls back if A does. Correct: B's INSERT ... ON CONFLICT waits for A; A commits → B returns the existing hold (200); A rolls back → B's insert goes in and B tries the stock itself. Practise this one again.
- 2026-12-21 (PC): ADR 0002 review. Concepts right after review, expression weak. Misses in round 1: computed `available` (write skew), double release seen as harmless (phantom stock), version-guarded update (retry storm), 'check status again' after a guarded update (check-then-act), 10x answer named a box not a failure. Fixed in round 2: stored column, double release = oversell. Practice: say-it-back drill.

- 2026-12-23 (pc): confirm drill 1.5/4. Q1 put payment status in inventory's WHERE (it lives in checkout's table, ADR 0001) and left out `expires_at > now()`. Q2 'returns nothing': right that nothing changes, but the saga needs to know *why* 0 rows (duplicate → fine, expired/released → refund) → result type. Q3 right (stock untouched). Q4 answered the happy path (CONFIRMED, 0, 200) for a webhook 3 s after expiry: correct is Rejected EXPIRED, available back to 1 after the sweep, order → REFUNDING. Pattern: **assumed the state instead of reading what the guard checks** (cousin of the row-lock weak spot).
