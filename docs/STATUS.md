# Status

Update this before ending any session (terminal, phone or cloud), in the same PR as the work (CLAUDE.md §1c).

## Handoff (2026-12-22, PC → remote/cloud)
Read this first in a cloud session.
- **Open:** PR #8 `feat/reserve-api` (CI green, e2e verified locally): Dhanvin reviews; merge only on his explicit "merge PR #8". After merge, watch the deploy and check `https://13-234-57-88.sslip.io/actuator/health`.
- **Before merging PR #8 (PC):** check that `/blinkut/env` has a `JWT_SECRET` of at least 32 bytes. The production deploy now stops if it's missing or empty (the running containers stay up).
- **Not on `main` until PR #8 merges:** the reserve endpoint, gateway JWT, eval hook. The live site still answers 403 for `/api/*`.
- **Dhanvin (remote):** design the TTL sweeper and `confirm()` (questions under In progress); find the webhook payload format. In a cloud session, he may dictate; implementation of these is his unless he says `build mode` for the piece.
- **Claude next, after PR #8 merges:** k6 hammer script (`load/reserve-hammer.js`) against the live deployment: eval setup → N users reserve one product at once → report RPS, p95, errors, and oversell count = holds − seeded (must be 0). k6 can't run in a cloud session without k6 installed; the PC runs it if needed.
- **Approved by Dhanvin, still to do (PC or GitHub):** delete merged remote branches `feat/inventory-reserve`, `fix/datasource-schema`, `docs/phone-access-status`. The cloud session's push access was refused (403) for deletes.
- **End of day (PC):** Day 2 Notion concepts page + growth log. Topics so far: test-first concurrency spec; claim-then-act with `INSERT ... ON CONFLICT` on a partial unique index; `setRollbackOnly` (returning a value commits); `UPDATE ... RETURNING` vs SELECT-then-UPDATE; same lock order = no deadlock; `search_path` trap (worked only because user name == schema name); idempotent no-op vs error; JWT HS256 vs RS256/JWKS; never trust a client-sent identity header; Spring Security `/error` dispatch trap; re-seed trap (old holds expiring on top of new stock); force-push avoided by merging instead of rebasing.

## Done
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
- feat/reserve-api: reserve endpoint end to end (gateway JWT → X-User-Id → inventory), POST /api/eval/setup, re-seed cancels old holds. Awaiting Dhanvin's review.

## In progress
- Claude: `feat/reserve-api` (PR open): `POST /api/cart/reserve` → 201 new / 200 existing hold / 409 sold out / 400 invalid / 401 no token; gateway validates HS256 JWT (JWT_SECRET) and sets X-User-Id from `sub`, stripping any client value; `POST /api/eval/setup` mints users + tokens and seeds stock via `/internal/eval/seed`. Local e2e on docker compose: 5 units, 50 concurrent users → 5×201, 45×409, available 0.
- Dhanvin: design the TTL sweeper (ADR 0002 §5): scheduled `SELECT ... WHERE status='HELD' AND expires_at < now() FOR UPDATE SKIP LOCKED LIMIT n` → `release(id, EXPIRED)`. Open question: why SKIP LOCKED if release() is already guarded, and what breaks if the SELECT and the releases run in different transactions?
- Dhanvin: design `confirm()` (guarded HELD → CONFIRMED), needed by the saga on Wed.
- Dhanvin: find the webhook payload format in the portal/FAQ (ADR 0003 open item; needed Wed).

## Next
- Tue: k6 hammer test against the live deployment (many users, few units, count afterwards). End of day: Day 2 Notion concepts page.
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
- 2026-12-22 (cloud): reviewed PR #8 with Dhanvin; on `feat/reserve-api`, fixed the re-seed race (stock first, then holds; test pushed first and seen failing in CI) and removed the public JWT_SECRET fallback from the production compose file. Maven Central is blocked in the cloud session, so Java tests ran in CI only.
- 2026-12-21 (cloud): reviewed repo activity from the phone, recorded phone access in this file. Docs only.
- 2026-12-22 (pc, later): reserve API + gateway auth + eval hook on feat/reserve-api; found the Spring Security /error trap (validation 400 shown as 401) and the re-seed trap (old holds expiring on top of new stock).
- 2026-12-22 (pc): start-of-day checks green. Merged PRs #3–#6: Redpanda in tests, V2 schema, explicit connection schema (latent search_path bug: tables were found only because DB user name == schema name), guarded reserve + release with the concurrency spec green. Warm-up drill: Q4 mechanism right (missed restock-in-same-tx + phantom stock), Q7 fixes right (missed the failure chain and bucketed stock).

## Learning notes
Daily concepts pages (Notion): [Day 1, 2026-12-21](https://app.notion.com/p/43d80e893b198143ba1afe398ce3f6ea)

- 2026-12-22: claim-then-act for idempotent reserve: INSERT ... ON CONFLICT on the partial unique index first, stock second; sold-out path must setRollbackOnly (returning a value commits). Answered the 'retry #1 rolls back' trap with the right conclusion but no mechanism (ON CONFLICT waits for the other transaction, then inserts). Missed the adjacent case: conflict seen, then the hold vanishes before the SELECT.
- 2026-12-22: release plan: first said 'no row → error' (wrong: idempotent no-op returns false) and 'update then insert' (it's two updates). Learn: UPDATE ... RETURNING instead of SELECT-then-UPDATE; assert the restock changed 1 row.

_(cloud sessions add notes here; the PC session moves them into the growth log)_
- 2026-12-22 (cloud): re-seed race: an UPDATE doesn't see or wait for another transaction's uncommitted INSERT; take the lock everyone goes through (stock row) before looking at holds; invariant: available + held = seeded. Dhanvin wasn't sure at first, explained in detail. `setRollbackOnly` on the sold-out path: answered correctly. Concurrent duplicate reserve: said B does nothing, and rolls back if A does. Correct: B's INSERT ... ON CONFLICT waits for A; A commits → B returns the existing hold (200); A rolls back → B's insert goes in and B tries the stock itself. Practise this one again.
- 2026-12-21 (PC): ADR 0002 review. Concepts right after review, expression weak. Misses in round 1: computed `available` (write skew), double release seen as harmless (phantom stock), version-guarded update (retry storm), 'check status again' after a guarded update (check-then-act), 10x answer named a box not a failure. Fixed in round 2: stored column, double release = oversell. Practice: say-it-back drill.
