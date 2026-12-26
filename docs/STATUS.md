# Status

Update this before ending any session (terminal, phone or cloud), in the same PR as the work (CLAUDE.md §1c).

## Handoff
Read this first in a cloud session.
- **Live (`main` = PR #35, 2026-12-26):** everything the brief requires (M1-M7), both good-to-haves (G1 chaos test, G2 dead letters + replay) and one bonus (nearest store with stock, ADR 0006). API, architecture and runbook docs are current.
- **Next:** (1) Sat night: rescan anything new for secrets, Dhanvin makes the repo public, then the ruleset on `main` (task 16); (2) Sun: walkthrough prep (18), submit (19); (3) Dhanvin reviews the Notion databases (My verdict / My decision). Optional, only if time is left: O23 (checkout p95), O28 (45 s wait after a consumer crash).
- **Still owed:** Day 4 and Day 5 Notion concepts pages, growth log.
- **Notion:** study guide in sync with PR #34 (databases: decisions #1-#127, optimizations O1-O28).

## Done
- 2026-12-26: **Demo products** (`feat/demo-products`, DECISIONS #128-#129): `deploy/demo-products.sql`, 8 products in 3 stores, stock and events in one transaction, repeatable. `DemoProductsScriptTest` runs the real file. Not run on the live site yet. Code by Claude.
- 2026-12-26: PR #35 merged (`8f626f8`), deploy green.
- 2026-12-26: **Secret scan before going public** (task 16, first half): all 126 commits and every PR branch, CI logs, PR text and CI build artifacts, with gitleaks plus an exact search. No real secret found; the flags were random test ids, throwaway test passwords and Docker Hub's own expired download links. Some CI jobs have no log to scan. Repeat for anything added before the repo goes public.
- 2026-12-25: PR #34 merged (`089ba12`), deploy green. 45 earlier payments were still there after the deploy: first live proof that payments survive a restart (O7).
- 2026-12-25: **Chaos test (G1)** (`feat/chaos-script`, DECISIONS #124-#127, `chaos/README.md`): SIGKILL each of 6 services mid-flow on a private local copy; 6/6 recovered, 0 lost, 0 oversold, 0 done twice. Found O28 (crashed consumer's events wait 45 s). Code by Claude (build mode).
- 2026-12-25: PR #33 merged (`3a95233`), deploy green. Repair run on the VM: the one stuck order (12-22 smoke test) went REFUNDING -> CANCELLED, payment REFUNDED; no waiting orders, no errors.
- 2026-12-25: **Payments survive a restart (O7)** (`fix/payment-mock-durable`, DECISIONS #119-#122): payment-mock on Postgres, pg-main init script repeatable and run on every deploy, one-off repair script for the stuck refund. Code by Claude.
- 2026-12-25: PR #32 merged (`f4646e2`), deploy green. Live: 4 dead-letter topics exist and are empty, `dlq.sh list` works on the VM. No event parked live yet.
- 2026-12-25: **Dead-letter topics + replay tool (G2)** (`feat/dead-letter-queue`, ADR 0007, DECISIONS #115-#118): all four consumers park what they can't process, with the reason; `deploy/dlq.sh list | replay | discard`; metric + dashboard panel; runbook §10. 6 new tests. Tool checked against a real Redpanda. Code by Claude.
- 2026-12-25: **Sold-out hint per quantity (O25) and deploy warm-up (O24)** (PR #31, DECISIONS #113-#114). 2 new tests, both fail on the old behaviour. First 500-user run after a deploy: p95 2.8 s → 1.26 s. Code by Claude (build mode).
- 2026-12-25: **Nearest store with stock (bonus)** (`feat/nearest-store`, ADR 0006, DECISIONS #107-#112): `POST /api/cart/reserve-nearest`, `POST /api/eval/stores`, Flyway V3 (store_location, one nearest hold per user and product). 7 inventory tests + 2 gateway tests; mutation check: without the unique index the retry race test fails. Code by Claude (build mode).
- 2026-12-24: **Saga hardening** (`fix/saga-paid-timer-payment-retry`, PR #19, from the Day 3 drawbacks review): PAID gets a timer (re-send `OrderPaid` after 1 min without a reply, guarded); payment create tried once in the request and retried in the background within the payment window (a short provider outage no longer expires every order). V4 index covers PAID. 2 new saga tests, each seen failing with its job disabled; checkout module 45/45. DECISIONS #81-#87, O8-O15. Code by Claude (build mode, Dhanvin's request).
- 2026-12-23: **Checkout saga** (`feat/checkout-saga`, items 6, 7, 9): `OrderSaga` (guarded transitions, outbox per transition), webhook applies at once (PAYMENT_PENDING → PAID/FAILED; late success → REFUNDING), inventory consumer (`OrderPaid` → confirm → `ReservationConfirmed`/`ConfirmRejected`; `OrderFailed`/`OrderExpired` → release), checkout consumer (→ CONFIRMED or REFUNDING), jobs every 5 s: inbox drain, payment timeout with reconciliation (cancel before expire), refunds until REFUNDED. 11 saga tests + 5 consumer tests, incl. 20 webhooks racing 4 timeout jobs; 3 mutation checks. Design `docs/design/checkout-saga.md`, DECISIONS #69-#80, O7. Code by Claude (build mode). PR #16 (relay) merged first on Dhanvin's standing permission. **PR #17 merged, deploy green; live end-to-end check:** 8 users reserve → checkout → GET polled: 6 CONFIRMED, 2 FAILED (payment-mock's 20% failure rate), all decided within 7.5 s of the last checkout.
- 2026-12-23: **Outbox relay** (`feat/outbox-relay`, backlog item 5 → option (a), item 8 relay part): one relay per service (inventory, checkout), advisory-lock leader, batch of 100 in id order, all acks before marking published, rollback + retry on failure, own 100 ms scheduler, fail-fast producer, topics declared (6 partitions, 7 days), `outbox.published` counter + `outbox.oldest.unpublished.age` gauge. 7 new tests; mutation check: without the lock, 4 relays publish 1000 messages for 250 events. Design doc `docs/design/outbox-relay.md`. Code by Claude.
- 2026-12-23: PR #15 merged (squash `1bf3e3d`), deploy green. **Live smoke test:** reserve 201 → checkout 201 `PAYMENT_PENDING` → same key replays byte-identical → other key same reservation 200 (existing order) → GET order without token 401, as another user 404 → webhook with a bad signature 401. Not checked live: payment-mock's webhook arriving (needs the VM log; the AWS connector was unauthorized this session).
- 2026-12-23: **Checkout API + webhook** (`feat/checkout-api`): `POST /api/checkout` (Idempotency-Key with lease and byte-identical replay, one order per reservation, owner check via inventory's new `GET /internal/reservations/{id}`, payment created after commit), `GET /api/orders/:id` (owner-scoped), `POST /api/payments/webhook` (raw-body HMAC first, ±5 min, aliases, 404 unknown order, dedupe + saga hook in one transaction). Gateway routes + webhook permitAll; fixed `X-User-Id: anonymousUser` leak. Full build green (71 tests), mutation-checked. Design doc `docs/design/checkout-api.md`. Code by Claude (build mode).
- 2026-12-23: **Payment mock** (`feat/payment-mock`): idempotent create on order id, 1-8 s delay, 20% fail, 10% duplicate webhooks, signed `X-Signature`, retries ≤6 with backoff + jitter, status/by-order/cancel/refund endpoints, guarded transitions. 13 tests, mutation-checked. Prod compose refuses to start without `PAYMENT_WEBHOOK_SECRET`. Design doc `docs/design/payment-mock.md`. Code by Claude (build mode).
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
- `feat/demo-products` (demo products script). Last merged: #33, #34, #35.

## Backlog: everything left (ordered; D = Dhanvin writes, C = Claude writes)
**Wed 12-23: M3 checkout saga** (ADR 0003)
1. D: put `PAYMENT_WEBHOOK_SECRET` into SSM `/blinkut/env` himself (Claude never reads or prints that parameter); **must happen before `feat/payment-mock` merges, or the deploy stops**. C: `:?` guard done (`feat/payment-mock`).
2. ~~C: payment-mock~~ done (`feat/payment-mock`): create payment (idempotent on order id), signed webhook after 1-8 s, 20% fail, 10% duplicate, retry up to 6 with backoff, `GET` status (reconciliation), `POST /internal/payments/{id}/refund`.
3. ~~C: webhook endpoint~~ done (`feat/checkout-api`) `POST /api/payments/webhook`: raw-body HMAC, constant-time, +/-5 min, 401 first; camelCase body + snake_case aliases; dedupe on `eventId`; 404 unknown order; gateway `permitAll` for this path.
4. ~~C: `POST /api/checkout` plumbing~~ done (`feat/checkout-api`): `Idempotency-Key` (same key + same body → stored response, different body → 422, in progress → 409), `orders.reservation_id` UNIQUE, owner check; `GET /api/orders/:id` (owner-scoped, 404 otherwise). Flyway V2 in checkout.
5. ~~Decision (D)~~: relay pulled forward to today (option a, DECISIONS #61); built on `feat/outbox-relay`.
6. ~~D: saga transitions~~ done by C in build mode (`feat/checkout-saga`): saga transitions + compensation (note: the brief says `GET /api/orders/:id` shows **CONFIRMED** once paid): PAYMENT_PENDING → PAID → CONFIRMED; → FAILED (release); timeout job with reconciliation (2 min) → EXPIRED; late success → REFUNDING → CANCELLED.
7. ~~C: tests~~ done (`CheckoutSagaTest`, `OrderEventsConsumerTest`): happy path, duplicate webhook, failed payment, timeout, late success after expiry → refund, same reservation with two Idempotency-Keys → one order.

**Thu 12-24 (remote): M4 events** (ADR 0004)
8. ~~C: outbox relay~~ done (`feat/outbox-relay`). ~~Event JSON Schemas + contract tests~~ done (`docs/events/`, DECISIONS #93). ~~Inventory stock events~~ done by C in build mode (#89, #94).
9. ~~D: idempotent consumers~~ done by C in build mode (`feat/checkout-saga`): idempotent consumers (dedupe table): inventory on OrderPaid/OrderFailed/OrderExpired, checkout on ReservationConfirmed/Rejected.
10. ~~C: catalog read model~~ done (`feat/m4-stock-events-catalog`): `GET /api/stores/:storeId/products` (public, cached, evicted by events), idempotent by version, `deploy/replay-catalog.sh` (#90, #91). ~~Notification worker~~ done (#92).

**Fri 12-25: M5 spike protection** (ADR 0005 to write first)
11. ~~C: measure O1~~ moved into the load test (#15): before/after numbers in `load/README.md`.
12. ~~ADR 0005 + spike protection~~ done (`feat/m5-spike-protection`, DECISIONS #95-#99): per-user rate limit, waiting room + 429 Retry-After, sold-out hint, upstream timeouts; catalog cache + isolation came with M4 (#91).

**Sat 12-26: M6 + M7**
13. ~~C: correlation IDs, RED metrics, dashboard~~ done (`feat/m7-observability`, DECISIONS #100, #101, #103).
14. ~~C: AI ops MCP server~~ done (`ops-mcp/`, #102); tested on a local chaos run (inventory stopped during 40 checkouts → top hypothesis: inventory unavailable).
15. ~~C: k6 on the deployment incl. the checkout flow~~ done (`feat/m6-load-tests`, `load/README.md` Day 4): full flow live 300/100 → 84 CONFIRMED, catalog consistent, 0 oversell, 0 5xx. Spike found the real bottleneck (gateway connections, not the hot row): fixed (#105, O22), **verified live**: 1000 users p95 2.2 s (was 6.3-11 s), 0 errors; open-model spike 150/s p95 352 ms.
16. ~~C: scan history for secrets~~ done 12-26, clean (rescan new commits just before). D: repo public at night. Then C: ruleset on `main` (PR + `ci / test` required, no force-push).

**Added 12-25 from a re-read of the brief** (bonus +30 and G1/G2 were never in this backlog)
- C: bonus, nearest store with stock: done, merged (#29) and verified live (`load/README.md`).
- ~~C: G2 dead-letter topic + replay tool~~ built (`feat/dead-letter-queue`). ~~C: G1 chaos script~~ built (`feat/chaos-script`).
- ~~C: O24 warm-up after deploy; O25 sold-out hint ignores quantity~~ done (PR #31). C: O23 (checkout p95) if time allows.

**Sun 12-27: M1 docs + submission**
17. ~~C: OpenAPI for every endpoint, event schema doc, README (run in 5 min), architecture diagram, runbook.~~ Done 12-24: `docs/api/openapi.yaml`, `docs/events/`, `README.md`, `docs/architecture.md`, `docs/runbook.md`.
18. D: walkthrough prep (consistency model, hardest race, broker choice, what breaks first at 10x); drill retest (row-lock waits, confirm).
19. Submit before 23:59.

**Learning (daily)**
- D: Day 2 practice Q1-Q3 and Day 3 practice Q1-Q3 (both open). Day 3 Notion page done (C). Walkthrough: read `docs/design/checkout-saga.md` §7 (the saga was built in build mode).

**Housekeeping**
- C: `chore/` bump `actions/checkout` + `actions/setup-java` (Node 20 deprecation).
- After grading: `EVAL_HOOKS_ENABLED` off; clean `hammer-*` rows (O3); ask before deleting AWS resources. GHCR token expires ~2027-01-20.

**After everything is complete**
- O4: a more sophisticated sweeper ([OPTIMIZATIONS.md](OPTIMIZATIONS.md)), scope defined by Dhanvin.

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
- 2026-12-26 (pc, midday): wrote the demo products script at Dhanvin's request. Notion still to update after the merge: hub, 6, 12, 13, decisions #128-#129.
- 2026-12-26 (pc): scanned the repo for secrets (clean), checked the brief line by line (nothing required is missing), refreshed stale docs. No design change, so no new decision rows and no Notion study guide change.
- 2026-12-25 (pc, late night): merged #34. Notion study guide updated: hub, 0, 1, 3, 5, 6, 7, 9, 11, 12, 13, both databases.
- 2026-12-25 (pc, late night): built and ran the chaos test (G1). Stopped the crash-looping local stack on Dhanvin's OK (its data is kept).
- 2026-12-25 (pc, night): merged #33 and repaired the stuck refund. Dhanvin weighed "first to check out wins" and kept the 5-minute hold (#123). Notion study guide updated: hub, 1, 3, 5, 7, 9, 11, 12, 13, both databases.
- 2026-12-25 (pc, night): merged #32; Notion study guide updated: hub, 0, 6, 9, 11, 12, 13, both databases. Found a refund that could never finish (the 12-22 smoke-test order) because the provider forgot the payment (O7); built the fix.
- 2026-12-25 (pc, evening): built G2 (dead letters + replay). Two big test suites at once ran the PC out of memory: O27.
- 2026-12-25 (pc, late afternoon): merged PR #31 on Dhanvin's instruction, deploy green, measured the warm-up live. AWS CLI login fixed (the PC clock was 2 min slow); aws-mcp reconnected.
- 2026-12-25 (pc, afternoon): merged PR #29 on Dhanvin's approval, deploy green, live check passed. Load test: correct in every run, no latency regression once warm. Notion study guide updated: hub, 0, 2, 9, 12, 13, decisions (#107-#112) and optimizations (O25, O26) databases.
- 2026-12-25 (pc): status check found the brief's bonus and G1/G2 missing from the backlog. Built the nearest-store bonus in build mode. Fixed a test leak in `GatewayAuthTest` (a hung-upstream request was recorded 3 s late, in the next test). Opened O25, O26. AWS CLI session expired: Dhanvin signs in again.
- 2026-12-24 (pc, ~07:25): PR #27 merged (CI green). Notion also updated: page 12 (W4 rewritten with the measured 10x answer; Q21-Q27 on catalog versions, gates that only say no, backpressure, no hidden retries, open vs closed load, correlation-id tracing, cold start), decision #106 row. **Paused here by Dhanvin.**
- 2026-12-24 (pc, ~07:00): task 17 docs: `docs/api/openapi.yaml` (6 public endpoints, validated with openapi-spec-validator), README that runs in 5 minutes, `docs/architecture.md` (service map, golden-path sequence, order state machine, consistency model), `docs/runbook.md`. Notion study guide updated: hub (built table, pages 14-15 in reading order, 10x answer), 0 (21 new terms), 10 and 11 (pointers to the databases, load-test finding), 13 (F2, F7-F12, N5-N10 → built/live with proofs); O23-O24 rows added to the optimizations database.
- 2026-12-24 (pc, ~06:30): PR #25 merged (CI green, deploy green: gateway 1 GiB, Caddy 128 MiB live). Live after-numbers recorded; O23 (checkout p95 3.5 s), O24 (cold start after deploy) opened; O11-O13 statuses corrected to built. Notion: decisions database (#1-#105) and optimizations database (O1-O22) created under the hub (pages 14, 15).
- 2026-12-24 (pc, early morning): merged PR #23 (M5) and #24 (M7, observability + ops MCP), deploys green; VM memory after M7: 2.1 GB used of 7.8 GB. M6 load tests: full flow PASS live; 1000-user spike → 502/500s traced with Prometheus to the gateway's per-request connections (inventory itself 0.19 s p50); pooled client + memory fix (#104, #105, O22).
- 2026-12-24 (pc, night): Dhanvin: "design and implement M requirements" until task 17, build mode, Claude decides and records options. PR A (M4): stock events, catalog read model + endpoint + cache + replay, notification worker, event schemas + contract tests. DECISIONS #89-#94, O16-O17.
- 2026-12-24 (pc): added the plain-words glossary (page 0) and the requirements → decisions map (page 13) to the Notion study guide; CLAUDE.md §1d: every session keeps the guide in sync with merged changes (DECISIONS #88). Merged PRs #20 and #21 on approval.
- 2026-12-24 (pc): merged PR #19 on Dhanvin's approval ("if all tests pass you can accept the PRs"); wrote the 12-chapter Notion architecture study guide.
- 2026-12-24 (pc, ~2am): drawbacks review of Day 3 (4 correctness gaps, design smells, process mistakes incl. Claude stretching the merge permission, DECISIONS #85). Dhanvin: write them down, build fixes 1 and 2 → PR #19.
- 2026-12-23 (pc, late night): Dhanvin short on time: "continue building today's goals, permission to merge pending PRs". Merged PR #16; built the saga + both consumers + saga tests (items 6, 7, 9) in build mode. DECISIONS #69-#80, O7.
- 2026-12-23 (pc, night): saga concept + drill 1.5/4, retest 3.5/4. Merged PR #15 on approval, deploy green, live smoke test (see Done). Built the outbox relay in build mode; DECISIONS #61-#68, O5-O6.
- 2026-12-23 (pc, evening): merged #13 (merge commit, branch kept) then retargeted and merged #14; secret confirmed in prod (payment-mock up). Built items 3-4 in build mode; found and fixed the gateway anonymousUser header leak. DECISIONS #53-#60.
- 2026-12-23 (pc, afternoon): built backlog items 1-2 in build mode: payment mock (13 tests, mutation-checked) and the prod `PAYMENT_WEBHOOK_SECRET` guard (verified with `docker compose config`). Fixed ADR 0003's retry window (31 s, not 63 s).
- 2026-12-23 (pc, midday): merged PR #11 (merge commit) and #12 (squash), both deploys green, health UP. #12 was closed by GitHub when #11's branch was deleted; recovered (DECISIONS #49). Retest passed. Webhook body decided (camelCase + aliases, 404 unknown order). Wrote the full backlog; O4 sweeper deferred.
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
Daily concepts pages (Notion): [Day 1, 2026-12-21](https://app.notion.com/p/43d80e893b198143ba1afe398ce3f6ea) · [Day 2, 2026-12-22](https://app.notion.com/p/43e80e893b1981e8ba9ff5464c69cc50) (practice questions at the end, concrete timeline format) · [Day 3, 2026-12-23](https://app.notion.com/p/43f80e893b198147854ef606e5d834b5) (saga, pivot, outbox, idempotent consumer, reconciliation; 3 practice questions)

**Architecture study guide (Notion, 12 chapters, end to end, for travel):** [Blinkut Flash Sale: architecture study guide](https://app.notion.com/p/43f80e893b1981b7a475d7d82082fba1): services, inventory, expiry, checkout + webhook, payment-mock, outbox + consumers, saga + timers, golden path, race timelines, DECISIONS #1-#87, gaps + 10x, self-test (20 questions + the walkthrough four, answers in toggles). State as of PR #19.

- 2026-12-22: claim-then-act for idempotent reserve: INSERT ... ON CONFLICT on the partial unique index first, stock second; sold-out path must setRollbackOnly (returning a value commits). Answered the 'retry #1 rolls back' trap with the right conclusion but no mechanism (ON CONFLICT waits for the other transaction, then inserts). Missed the adjacent case: conflict seen, then the hold vanishes before the SELECT.
- 2026-12-22: release plan: first said 'no row → error' (wrong: idempotent no-op returns false) and 'update then insert' (it's two updates). Learn: UPDATE ... RETURNING instead of SELECT-then-UPDATE; assert the restock changed 1 row.

- 2026-12-22 (pc): concurrent duplicate reserve, second try: 'B waits' right; 'B is aborted if A rolls back' wrong again: A's row vanishes, so B's insert goes in and B tries the stock itself. Same mechanism as EvalPlanQual: wait, then re-check. Third attempt tomorrow.

- 2026-12-22 (pc): 'why does a sold-out reserve wait for the lock?' Reason right: it must not decide on stale data. Line wrong: named `claimed.isEmpty()` (that's the ON CONFLICT branch for an existing hold). The wait is in the guarded `UPDATE stock ... WHERE available >= :qty`: an UPDATE must lock the row to re-check its WHERE on the latest committed version (EvalPlanQual). Follow-up: a lock-free SELECT before it is safe because a stale 'sold out' only under-sells briefly, and a stale 'available' is still caught by the guarded UPDATE.

- 2026-12-22 (pc): sweeper drill in the new concrete format (timeline + fixed answer shape): 1/4. Said checkout's UPDATE 'returns right away since status isn't updated yet' (it blocks on the sweeper's row lock) and '2 rows' (0: EvalPlanQual re-check sees RELEASED, confirm returns false); EXPIRED is a reason, not a status; release restocks. Same root miss as the duplicate-reserve drill (3rd time today): **a write never acts on a locked row; it waits, then re-checks.** Sweeper design: first query condition backwards (`created + ttl > now`), no status guard, unbounded. Good: per-reservation trade-off question, 'max lag ≈ interval', asked for alternatives.

- 2026-12-24 (pc): **measure before fixing.** The 1000-user slowdown was blamed on the hot stock row (O1); server metrics showed inventory at 0.19 s and the gateway at 1.4-2.1 s per call (a new connection per request + memory limit). Fix: a connection pool as a per-service bulkhead (#105). Also learned: HTTP clients can hide retries (HC5 retries 429 after Retry-After, the JDK client re-sends a GET once on a dropped connection), which silently breaks backpressure and changes test counts; open vs closed load models; a cold JVM after a deploy. Process mistake (Claude): branched from a stale local `main`, so PR #27 conflicted and GitHub ran no CI on it until the merge was fixed. Always `git pull` before branching.

- 2026-12-25 (pc): concepts to go through: a uniqueness rule must cover the same scope as the promise (per store vs per product); one long transaction vs several short ones (locks kept after a lost race, deadlock by lock order); HOT updates (why `available` is not indexed); "sold out" vs "busy".

_(cloud sessions add notes here; the PC session moves them into the growth log. Moved up to 2026-12-22.)_
- 2026-12-22 (cloud): re-seed race: an UPDATE doesn't see or wait for another transaction's uncommitted INSERT; take the lock everyone goes through (stock row) before looking at holds; invariant: available + held = seeded. Dhanvin wasn't sure at first, explained in detail. `setRollbackOnly` on the sold-out path: answered correctly. Concurrent duplicate reserve: said B does nothing, and rolls back if A does. Correct: B's INSERT ... ON CONFLICT waits for A; A commits → B returns the existing hold (200); A rolls back → B's insert goes in and B tries the stock itself. Practise this one again.
- 2026-12-21 (PC): ADR 0002 review. Concepts right after review, expression weak. Misses in round 1: computed `available` (write skew), double release seen as harmless (phantom stock), version-guarded update (retry storm), 'check status again' after a guarded update (check-then-act), 10x answer named a box not a failure. Fixed in round 2: stored column, double release = oversell. Practice: say-it-back drill.

- 2026-12-23 (pc): confirm drill 1.5/4. Q1 put payment status in inventory's WHERE (it lives in checkout's table, ADR 0001) and left out `expires_at > now()`. Q2 'returns nothing': right that nothing changes, but the saga needs to know *why* 0 rows (duplicate → fine, expired/released → refund) → result type. Q3 right (stock untouched). Q4 answered the happy path (CONFIRMED, 0, 200) for a webhook 3 s after expiry: correct is Rejected EXPIRED, available back to 1 after the sweep, order → REFUNDING. Pattern: **assumed the state instead of reading what the guard checks** (cousin of the row-lock weak spot).

- 2026-12-23 (pc): retest passed: duplicate confirm at 10:05:01 is acknowledged without change (`AlreadyConfirmed`), `available` unchanged. Note the trap it avoided: the hold is past `expires_at` by then, but expiry only matters for HELD rows; a CONFIRMED hold is final.
