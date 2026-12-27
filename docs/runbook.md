# Runbook

How to deploy, look inside, and fix the live system. Every command assumes the repo root.

**Live:** https://13-234-57-88.sslip.io · **VM:** `blinkut-vm` (`i-0261142c3933462db`, ap-south-1, 2 vCPU / 8 GB),
app dir `/opt/blinkut` · **Access:** AWS SSM only (no SSH, no open ports except 80/443 on Caddy).

## 1. Deploy

Merging to `main` deploys. CI (`.github/workflows/ci.yml`) runs `verify` → builds images → pushes to GHCR →
assumes the deploy role by GitHub OIDC → SSM Run Command runs `deploy/remote-deploy.sh` on the VM. That
script reads `/blinkut/env` from SSM Parameter Store into `.env`, pulls the images, runs
`docker compose up -d`, waits for health, and prints `free -m` and `docker stats`.

- **Watch it:** `gh run list --limit 3`, then `gh run view <id> --log | grep -A40 'deploy'`.
- **A red deploy prints the VM-side output in the job log.** Read it before retrying.
- **Roll back:** revert the PR (`gh pr create` from a `git revert` branch) and merge it. No manual changes on the VM.
- **Right after a deploy the JVMs are cold** (O24): the first big crowd can see 5xx. Send a few hundred
  requests (e.g. `k6 run -e USERS=200 -e STOCK=20 load/reserve-hammer.js`) before a planned sale.

## 2. Health checks

```bash
curl -s https://13-234-57-88.sslip.io/actuator/health          # gateway: {"status":"UP"}
curl -s https://13-234-57-88.sslip.io/api/stores/s1/products   # catalog answers (public)
```

On the VM (SSM session, see 3): `cd /opt/blinkut && docker compose -f docker-compose.yml -f deploy/docker-compose.prod.yml ps`.

## 3. Getting onto the VM, Grafana and Prometheus (SSM)

Needs the AWS CLI with credentials for the project and the Session Manager plugin.

```bash
# Shell on the VM
aws ssm start-session --target i-0261142c3933462db

# Forward Grafana / Prometheus / Loki (they listen on the VM's loopback only)
aws ssm start-session --target i-0261142c3933462db --document-name AWS-StartPortForwardingSession \
  --parameters '{"portNumber":["3000"],"localPortNumber":["3000"]}'   # Grafana → http://localhost:3000
# same with 9090 (Prometheus) and 3100 (Loki), one terminal each
```

Grafana dashboard: **"Blinkut: RED, spike protection, saga"** (rate, 5xx, p95 per service and route;
reserve outcomes; 429 shedding; saga states and the oldest order per state; outbox and catalog lag).

## 4. Ask the AI-ops copilot (ops-mcp)

With Prometheus (9090) and Loki (3100) forwarded (or the local `--profile obs` stack):

```bash
claude mcp add blinkut-ops -e PROMETHEUS_URL=http://localhost:9090 -e LOKI_URL=http://localhost:3100 \
  -- uv run --directory ops-mcp blinkut-ops-mcp
```

Then ask *"why did checkout errors spike at 20:03?"*. Tools: `explain_spike`, `trace_request(correlation_id)`,
`service_health`, `query_metrics`, `search_logs`. Details: `ops-mcp/README.md`.

## 5. Follow one request

Every response has `X-Correlation-Id`. In Grafana → Explore → Loki:
`{service=~".+"} | json | correlation_id="<id>"`, or `trace_request("<id>")` in the copilot. The id is carried
on HTTP calls, in events (`correlation_id` field) and by saga timers, so one order's lines from gateway,
inventory, checkout and notification-worker show up together.

## 6. Symptoms → what to look at

| Symptom | First check | Likely cause / action |
|---|---|---|
| Many 5xx at the gateway | Grafana 5xx by route; `explain_spike` | Upstream down or slow (look at `up` and the service's p95). Cold JVM after a deploy (O24). |
| Many 429 | `reserve.shed{reason}`, `gateway.rate_limited` | Working as designed under a spike (ADR 0005). Tune `inventory.admission.*` (per-item 2, global 8, max-waiting-per-item 400, max-wait 2 s) only after measuring. |
| Orders stuck in PAYMENT_PENDING | `saga.oldest.age{status="PAYMENT_PENDING"}` | payment-mock down or webhooks not arriving (payment-mock calls checkout directly, so check both containers and their logs; for an external provider, check the Caddy → gateway route). The 2-min timeout + reconcile resolve them. |
| Orders stuck in PAID | `saga.oldest.age{status="PAID"}`, `saga.paid.resent` | inventory consumer behind or down; the PAID timer re-sends OrderPaid every minute. |
| Orders stuck in REFUNDING, `refund not possible yet ... NOT_FOUND` | `deploy/restore-lost-payments.sh` (shows only) | The provider lost the payment (before DECISIONS #119, on every deploy). Checkout has the success on record: run again with `--apply`; the refund job then finishes. |
| Catalog shows old stock | `catalog.event.lag`, `outbox.oldest.unpublished.age` | Relay or broker behind. If the copy is wrong, replay it (7). |
| Dead letters on the dashboard | `deploy/dlq.sh list <consumer>` | An event failed for 5 min or was malformed. Fix the cause, then replay (section 10). |
| Gateway restarts / slow under load | `docker stats`, `memory.events` in the container | Memory limit hit (DECISIONS #105: gateway has 1 GiB, heap 60%). |

## 7. Rebuild the catalog read model (replay)

Safe any time: inventory is the source of truth; the catalog is a copy, and its updates are idempotent by version.

```bash
# On the VM, in /opt/blinkut
COMPOSE="docker compose -f docker-compose.yml -f deploy/docker-compose.prod.yml --profile apps" deploy/replay-catalog.sh
# Locally
deploy/replay-catalog.sh
```

Limit: topics keep 7 days (DECISIONS #67, O17).

## 8. Load test and chaos

Every deploy ends with a warm-up (`deploy/warmup.py`, stores `warmup-*`, about 30-60 s; look for `warm-up round` in the
deploy job's output). To run it by hand on the VM: `python3 deploy/warmup.py "$SITE" 60` in `/opt/blinkut`.

```bash
k6 run -e BASE_URL=https://13-234-57-88.sslip.io load/reserve-hammer.js        # 500 users, 50 units
k6 run -e BASE_URL=https://13-234-57-88.sslip.io load/flash-sale-flow.js       # reserve → checkout → final
k6 run -e BASE_URL=https://13-234-57-88.sslip.io load/reserve-spike.js         # open model
```

Results are written to `load/results/`; reading them: `load/README.md`. Each run seeds its own store via
`/api/eval/setup` (cleanup: O3).

Chaos test (local only, `chaos/README.md`): kills a service while orders are in flight and checks that every order
recovers. `python chaos/chaos.py up`, then `run inventory-service` or `run all`, then `down`.

After a crash (not a deploy), a consumer's events wait about 45 s before they move again (O28). That is normal; wait
a minute before looking for another cause.

## 9. Secrets and access

- Secrets live only in SSM Parameter Store (`/blinkut/env`, `/blinkut/ghcr-token`) and GitHub Actions secrets.
  Never in the repo, the logs or a test.
- **Rotate the webhook or JWT secret:** update `/blinkut/env` in Parameter Store, then redeploy (re-run the
  last `main` workflow). Rotating `JWT_SECRET` logs everyone out; rotating `PAYMENT_WEBHOOK_SECRET` needs
  payment-mock and checkout to restart together (both read it from the same `.env`).
- GHCR pull token expires around 2027-01-20: replace `/blinkut/ghcr-token` before then.
- After grading: set `EVAL_HOOKS_ENABLED=false` in `/blinkut/env` (the setup hook issues tokens to anyone).

## 10. Dead letters (ADR 0007)

An event a consumer can't process is parked in `<consumer>.dlq` with its reason. Nothing is lost, but nobody retries it until you do.

```bash
# On the VM, in /opt/blinkut (locally: leave COMPOSE out)
export COMPOSE="docker compose -f docker-compose.yml -f deploy/docker-compose.prod.yml --profile apps"
deploy/dlq.sh list    inventory-service   # what and why: dlq-error, dlq-origin=topic/partition@offset
deploy/dlq.sh replay  inventory-service   # after fixing the cause; safe to repeat
deploy/dlq.sh discard inventory-service   # can never work and isn't needed
```

Consumers: `inventory-service`, `checkout-service`, `catalog-service`, `notification-worker`.

- Database was down → replay. Bug in the consumer → deploy the fix, then replay. Malformed event → fix the producer; discard.
- A replayed event that still fails comes back to the same list.
- `replay` says "sent N of M": the bookmark didn't move; run it again.

## 11. Demo products

`deploy/demo-products.sql` adds 8 products in the stores `demo`, `demo-indiranagar` and `demo-hsr`. The same command
resets their stock. It cancels open holds on those items, so don't run it while someone is demoing a checkout.

```bash
# On the VM, in /opt/blinkut (locally: drop the two -f options)
docker compose -f docker-compose.yml -f deploy/docker-compose.prod.yml exec -T postgres-inventory \
  psql -v ON_ERROR_STOP=1 -U postgres -d inventory < deploy/demo-products.sql
```

Items missing from the list after a few seconds: the event didn't arrive. Check the relay and the catalog's consumer (§6).
