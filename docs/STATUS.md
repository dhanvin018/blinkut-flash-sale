# Status

Update this before ending any session (terminal, phone or cloud), in the same PR as the work (CLAUDE.md §1c).

## Done
- 2026-12-22: tests on Redpanda (PR #3); V2 stock + reservation migration, reviewed by Dhanvin, deployed (PR #5).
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
- feat/inventory-reserve (PR #4, review): ReservationConcurrencyTest (6 tests, the ADR 0002 spec) + ReservationService contract + StockAdmin seed. JdbcReservationService is Dhanvin's to implement; red until then. Needs PR #6.
- fix/datasource-schema: set Hikari `schema` per service; tests failed to find Flyway tables because search_path only matched when user name == schema name

## In progress
- reserve() + release(): Dhanvin's designs, Claude's code at his request; all 6 concurrency tests pass (3 runs). Awaiting Dhanvin's review of PR #4.
- V2 migration: Claude wrote it on Dhanvin's request; Dhanvin reviews (PR). Dhanvin then implements JdbcReservationService (PR #4).
- Dhanvin: find the webhook payload format in the portal/FAQ (ADR 0003 open item).

## Next
- ADR 0005 (waiting room + rate limits, M5): not designed yet; Thu/Fri.
- Inventory reserve + eval hook + k6 hammer test (Tue).
- Checkout saga + payment mock + idempotency (Wed).
- Thu (remote, Dhanvin travelling): outbox + consumers + read model.
- Fri/Sat: spike protection, observability + AI ops, load test, deploy hardening. Repo public Sat night.
- Sun: docs, OpenAPI, walkthrough prep. Deadline 23:59.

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
- 2026-12-21 (cloud): reviewed repo activity from the phone, recorded phone access in this file. Docs only.

## Session log
- 2026-12-22 (pc): found latent search_path bug (tables found only because DB user name == schema name); fixed explicitly. Start-of-day checks green (main CI, live health UP, no open PRs). Test broker switched to Redpanda.

## Learning notes
- 2026-12-22: claim-then-act for idempotent reserve: INSERT ... ON CONFLICT on the partial unique index first, stock second; sold-out path must setRollbackOnly (returning a value commits). Answered the 'retry #1 rolls back' trap with the right conclusion but no mechanism (ON CONFLICT waits for the other transaction, then inserts). Missed the adjacent case: conflict seen, then the hold vanishes before the SELECT.
- 2026-12-22: release plan: first said 'no row → error' (wrong: idempotent no-op returns false) and 'update then insert' (it's two updates). Learn: UPDATE ... RETURNING instead of SELECT-then-UPDATE; assert the restock changed 1 row.
Daily concepts pages (Notion): [Day 1, 2026-12-21](https://app.notion.com/p/43d80e893b198143ba1afe398ce3f6ea)

_(cloud sessions add notes here; the PC session moves them into the growth log)_
- 2026-12-21 (PC): ADR 0002 review. Concepts right after review, expression weak. Misses in round 1: computed `available` (write skew), double release seen as harmless (phantom stock), version-guarded update (retry storm), 'check status again' after a guarded update (check-then-act), 10x answer named a box not a failure. Fixed in round 2: stored column, double release = oversell. Practice: say-it-back drill.
