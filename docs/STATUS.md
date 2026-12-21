# Status

Update this before ending any session (terminal, phone or cloud), then commit and push.

## Done
- 2026-12-21: AWS set up (Free plan, $100 credits, ap-south-1, CLI profile `blinkut` on Dhanvin's PC). Private GitHub repo created. ADR drafts 0001, 0003, 0004 written by Claude; ADR 0002 questions written.

## In progress
- Dhanvin: answering ADR 0002 (inventory consistency). Then Claude reviews it.
- Claude: Maven multi-module scaffold, docker-compose (Postgres, Redpanda, Redis), GitHub Actions build.

## Next
- Accept/change ADRs 0001, 0003, 0004 (Dhanvin).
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
