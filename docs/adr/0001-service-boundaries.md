# ADR 0001: Service boundaries and runtime layout

- Status: Proposed (draft by Claude, 2026-12-21; to be challenged and accepted by Dhanvin)
- Deciders: Dhanvin

## Context

The brief asks for 3+ services and a broker: a catalog read service (CQRS + cache), an inventory service (source of truth, reservations with TTL), a checkout service (saga across inventory and payment), an event backbone with an outbox, and a notification worker. It also fixes an HTTP contract and test hooks that automated tests call on our deployment.

Constraints:
- One developer, deadline Sun 2026-12-27 23:59, so every extra service costs build, deploy and debug time.
- Deployment on one AWS VM (Free plan, probably about 8 GB of RAM), so every JVM must fit a memory budget.
- The walkthrough will ask about the consistency model and what breaks first at 10x, so boundaries must follow data ownership, not convenience.

## Decision

Six deployables plus infrastructure, with each service owning its data (one Postgres instance, one schema per service; no service reads another's schema).

| Service | Owns (data) | Exposes | Talks to |
|---|---|---|---|
| `gateway` (Spring Cloud Gateway) | users and tokens for the eval hook | single public entry: auth (JWT), rate limiting, waiting room, correlation ID, routing; `POST /api/eval/setup` | all services over HTTP; Redis for limits and the waiting room |
| `catalog-service` | read model: products and available stock per store (`catalog` schema) + Redis cache | `GET /api/stores/:storeId/products` | consumes inventory events |
| `inventory-service` | stock and reservations (`inventory` schema), **the only source of truth for stock** | `POST /api/cart/reserve`, internal seed endpoint | produces inventory events via outbox; consumes order events |
| `checkout-service` | orders, idempotency keys, saga state (`checkout` schema) | `POST /api/checkout`, `POST /api/payments/webhook`, `GET /api/orders/:id` | calls payment-mock; produces order events via outbox; consumes inventory events |
| `payment-mock` | fake payment intents | create-payment endpoint | sends delayed, HMAC-signed, sometimes failing webhooks to checkout |
| `notification-worker` | sent-notification log (dedupe) | none | consumes order events |

Infrastructure: Postgres 16, Redpanda (ADR 0004), Redis, Caddy (HTTPS), Prometheus + Grafana + Loki (M7). The AI ops MCP server (M7) is a seventh, small process added late.

```mermaid
flowchart LR
  C[Client / k6] --> GW[gateway<br/>JWT · rate limit · waiting room]
  GW --> CAT[catalog-service]
  GW --> INV[inventory-service]
  GW --> CHK[checkout-service]
  CHK --> PAY[payment-mock]
  PAY -. signed webhook .-> CHK
  INV -- outbox --> BUS[(Redpanda)]
  CHK -- outbox --> BUS
  BUS --> CAT
  BUS --> INV
  BUS --> CHK
  BUS --> NOTIF[notification-worker]
  CAT --- R[(Redis cache)]
  INV --- PG[(Postgres:<br/>schema per service)]
  CHK --- PG
  CAT --- PG
```

Stack: Java 21, Spring Boot 4.2, virtual threads on, Maven multi-module repo, one Docker image per service.

## Alternatives considered

- **Modular monolith with logical modules.** Fastest to build and run, but the brief scores "clear service boundaries" and needs 3+ services. Rejected.
- **Database per service (separate Postgres instances).** Strongest isolation, but costs about 3x the memory on one VM. Schema per service with separate DB users keeps the ownership rule enforceable at lower cost. Trade-off accepted: one Postgres is a shared failure domain.
- **Payment handling inside checkout.** Fewer moving parts, but the brief wants a mock provider with delayed, signed webhooks; a separate process makes the asynchrony real and testable.

## Consequences

- Good: each walkthrough answer maps to one owner (stock → inventory, order state → checkout, views → catalog).
- Good: catalog serves from its own read model and cache, so it stays up when inventory is slow (M5).
- Cost: about 6 JVMs on one VM. Mitigation: `-Xmx256m`–`384m`, virtual threads instead of large thread pools, measured with Grafana. Revisit if the VM is capped at 8 GB.
- Cost: cross-service flows are eventually consistent (catalog lags inventory by seconds). That's explicitly allowed by M4.
- Risk: the gateway is a single entry point and a 10x bottleneck. Answer for "what breaks first": discussed in ADR 0002 and the load test write-up.
