# Blinkut Flash Sale

Zero-oversell inventory for a festival flash sale: thousands of people try to buy a few hundred units at
8 PM, and nobody may get a unit that doesn't exist, pay twice, or lose their money.

**Live:** https://13-234-57-88.sslip.io (health: `/actuator/health`) · **API:** [`docs/api/openapi.yaml`](docs/api/openapi.yaml) ·
**Events:** [`docs/events/`](docs/events/) · **Architecture:** [`docs/architecture.md`](docs/architecture.md) ·
**Runbook:** [`docs/runbook.md`](docs/runbook.md) · **Decisions:** [`docs/DECISIONS.md`](docs/DECISIONS.md) + [`docs/adr/`](docs/adr/)

## What it does

```mermaid
flowchart LR
  C[Client] --> CADDY[Caddy HTTPS] --> GW[gateway<br/>JWT, rate limit, routing]
  GW --> INV[inventory<br/>stock + holds]
  GW --> CHK[checkout<br/>orders + saga]
  GW --> CAT[catalog<br/>read model]
  CHK --> PAY[payment-mock]
  PAY -. signed webhook .-> CHK
  INV & CHK -- outbox --> BUS[(Redpanda)]
  BUS --> INV & CHK & CAT & NOTIF[notification-worker]
```

1. **Reserve** (`POST /api/cart/reserve`): inventory takes a unit with one guarded
   `UPDATE stock SET available = available - :qty WHERE available >= :qty`. That statement is the only
   way to take stock, so two buyers can never get the last unit (ADR 0002). The hold lives 5 minutes.
   **Bonus:** `POST /api/cart/reserve-nearest` holds a unit at the nearest store within 10 km that has
   stock (ADR 0006).
2. **Spike protection** in front (ADR 0005): per-user token bucket at the gateway, an in-memory sold-out
   hint, and a bounded waiting room per item that answers **429 + Retry-After** instead of queueing forever.
3. **Checkout** (`POST /api/checkout` + `Idempotency-Key`): one order per hold, retries replayed byte for byte,
   payment created keyed by the order id (no double charge).
4. **Payment webhook** (`X-Signature: t=…,v1=HMAC-SHA256`): verified first, stored once (inbox), and the
   **saga** moves the order to PAID → CONFIRMED (inventory confirms the hold), or FAILED/EXPIRED (inventory
   releases it). A late success after expiry is refunded, never revived (ADR 0003).
5. **Events** go out through a transactional **outbox** to Redpanda; the catalog keeps a **read model** of
   stock (`GET /api/stores/:id/products`), idempotent by version and replayable; the notification worker
   sends one message per final outcome (ADR 0004).
6. **Observability:** correlation id on every log line, HTTP call and event; RED metrics; Grafana; an
   **AI-ops MCP server** that answers "why did checkout errors spike at 20:03?" from metrics and logs.

## Run it in 5 minutes

Needs Docker (with Compose v2) and ~6 GB free RAM. Java is only needed to run tests outside Docker.

```bash
git clone https://github.com/dhanvin018/blinkut-flash-sale && cd blinkut-flash-sale
cp .env.example .env                       # placeholders are fine locally
docker compose --profile apps up -d --build   # first build ~3-5 min
curl -s localhost:8080/actuator/health        # {"status":"UP"}
```

Add 8 demo products in 3 stores (optional; run it again to reset their stock):

```bash
docker compose exec -T postgres-inventory psql -v ON_ERROR_STOP=1 -U postgres -d inventory < deploy/demo-products.sql
curl -s localhost:8080/api/stores/demo/products   # also demo-indiranagar, demo-hsr
```

Try a sale (needs `jq`):

```bash
# 3 units, 2 users
SETUP=$(curl -s -X POST localhost:8080/api/eval/setup -H 'Content-Type: application/json' \
  -d '{"store_id":"demo","product_id":"p1","stock":3,"users":2}')
TOKEN=$(echo "$SETUP" | jq -r '.users[0].token')

RES=$(curl -s -X POST localhost:8080/api/cart/reserve -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' -d '{"store_id":"demo","product_id":"p1","qty":1}')
echo "$RES"                                   # {"reservation_id":"…"}

ORDER=$(curl -s -X POST localhost:8080/api/checkout -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' -H 'Idempotency-Key: demo-1' \
  -d "{\"reservation_id\":\"$(echo "$RES" | jq -r .reservation_id)\"}")
echo "$ORDER"                                 # status PAYMENT_PENDING

sleep 10                                      # the mock pays in 1-8 s (20% fail on purpose)
curl -s localhost:8080/api/orders/$(echo "$ORDER" | jq -r .id) -H "Authorization: Bearer $TOKEN"
curl -s localhost:8080/api/stores/demo/products   # available: 2 (or 3 if the payment failed)
```

Add `--profile obs` for Prometheus (:9090), Loki (:3100) and Grafana (http://localhost:3000, dashboard
"Blinkut: RED, spike protection, saga"). Stop with `docker compose --profile apps --profile obs down`.

## Tests

```bash
./mvnw -B verify                       # all modules; Testcontainers (Postgres 16, Redpanda), needs Docker
./mvnw -B -pl inventory-service verify # one module
uv run --directory ops-mcp pytest -q   # AI-ops MCP server
```

Tests are the spec for the hard parts: `ReservationConcurrencyTest` (200 threads, 5 units → exactly 5
winners), `ReservationSweeperTest` (4 sweepers, no deadlock), `CheckoutApiTest` (concurrent same key /
different keys), `CheckoutSagaTest.webhookRacingTimeoutNeverLosesMoney`, `OutboxRelayTest` (4 relays,
each event once), event **contract tests** against `docs/events/*.schema.json`, `GatewayAuthTest` (JWT,
rate limit, hung upstream, no hidden retry of a 429).

## Load test (k6, on the live site)

```bash
k6 run load/reserve-hammer.js                         # 500 users, 50 units, all at once
k6 run -e USERS=1000 -e STOCK=100 load/reserve-hammer.js
k6 run load/flash-sale-flow.js                        # reserve → checkout → order final; catalog must match
k6 run load/reserve-spike.js                          # open model: new users per second
```

Latest (2026-12-24, live, one 2-vCPU VM): **1000 users → exactly 100 winners, 0 oversell, 0 errors,
p95 2.2 s, 189 req/s**; 150 new users/s → p95 352 ms; full flow → 80 CONFIRMED, 20 FAILED, catalog
consistent. The test also found the real bottleneck (the gateway's connections, not the hot row). Details:
[`load/README.md`](load/README.md).

## Repository

| Path | What |
|---|---|
| `gateway/` | Spring Cloud Gateway (MVC): JWT, `X-User-Id`, per-user rate limit, routes, eval setup |
| `inventory-service/` | Stock, reservations, TTL sweeper, waiting room, sold-out hint, outbox, saga consumer |
| `checkout-service/` | Checkout API, idempotency, webhook inbox, saga + timers, outbox |
| `catalog-service/` | Read model of stock from events, cache, `GET /api/stores/:id/products` |
| `payment-mock/` | Fake provider: delays, failures, duplicate and retried signed webhooks |
| `notification-worker/` | One notification per final order outcome |
| `ops-mcp/` | AI-ops MCP server (Python) over Prometheus + Loki |
| `load/` | k6 scripts and results |
| `chaos/` | Chaos test: kill a service mid-flow, check that every order recovers |
| `deploy/`, `.github/workflows/` | Production compose, Caddy, deploy via GitHub OIDC → AWS SSM (no SSH) |
| `docs/` | ADRs, design docs, decisions, optimizations, API, events, runbook |

Stack: Java 21, Spring Boot 4.2 (virtual threads), Postgres 16, Redpanda, Docker Compose, Caddy, GitHub
Actions, one AWS EC2 VM (ap-south-1). Redis is deployed for scaling out later; today caches and limits are in
process memory (OPTIMIZATIONS O16, O18).

Built with AI assistance (Claude Code). Design decisions and their trade-offs are recorded in
[`docs/adr/`](docs/adr/) and [`docs/DECISIONS.md`](docs/DECISIONS.md).
