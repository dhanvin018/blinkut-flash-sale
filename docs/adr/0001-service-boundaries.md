# ADR 0001: Service boundaries and runtime layout

- Status: **Accepted** (2026-12-21).
- Deciders: Dhanvin

## Context

The brief asks for 3+ services and a broker: a catalog read service (CQRS + cache), an inventory service (source of truth, reservations with TTL), a checkout service (saga across inventory and payment), an event backbone with an outbox, and a notification worker. It also fixes an HTTP contract and test hooks that automated tests call on our deployment, and requires "auth between client and services" (M1).

Constraints:
- One developer, deadline Sun 2026-12-27 23:59, so every extra service costs build, deploy and debug time.
- Deployment on one AWS VM (Free plan, probably about 8 GB of RAM), so every process must fit a memory budget.
- The consistency model and the behaviour at 10x load depend on where data lives, so boundaries must follow data ownership, not convenience.

## Decision

### Services

Six deployables. **Each service owns its data; no service reads or writes another service's tables.** Data crosses a boundary only through an HTTP API or an event.

| Service | Owns (data) | Exposes | Talks to |
|---|---|---|---|
| `gateway` (Spring Cloud Gateway, MVC) | users and their tokens (`gateway` state in Redis; issued by the eval hook) | **the only public entry**: JWT check, rate limiting, waiting room, sold-out flag check (ADR 0002), correlation ID, routing; `POST /api/eval/setup` | all services over HTTP; Redis |
| `catalog-service` | read model: products and available stock per store + Redis cache | `GET /api/stores/:storeId/products` | consumes inventory events |
| `inventory-service` | stock and reservations, **the only source of truth for stock** | `POST /api/cart/reserve`; internal: seed stock, get reservation | produces inventory events via outbox; consumes order events |
| `checkout-service` | orders, idempotency keys, saga state | `POST /api/checkout`, `POST /api/payments/webhook`, `GET /api/orders/:id` | calls inventory (read reservation) and payment-mock; produces order events via outbox; consumes inventory events |
| `payment-mock` | fake payment intents | internal: create payment | sends delayed, HMAC-signed, sometimes failing webhooks to checkout |
| `notification-worker` | sent-notification log (dedupe) | none | consumes order events |

`/api/eval/setup` (enabled only when `EVAL_HOOKS_ENABLED=true`): the gateway creates the users and signs their tokens, then calls inventory's internal seed endpoint for the stock. The gateway owns identity; inventory owns stock.

### D1. Where data lives: inventory gets its own Postgres instance; the rest share one

| Postgres instance | Databases / schemas | Login roles | Why |
|---|---|---|---|
| **`pg-inventory`** | database `inventory`, schema `inventory` | `inventory` | The hot-row service (ADR 0002). Its CPU, memory, connections and disk I/O are not shared with anything, so browsing load, saga traffic or a slow query elsewhere can't starve the reserve path. |
| **`pg-main`** | database `blinkut`, schemas `catalog`, `checkout`, `notification` | one role per schema, each owning only its schema | Lower-risk workloads. They share resources to save memory on one VM; ownership is still enforced by the separate roles. |

Rules that make this enforceable, not just a convention:
- Each service connects with **its own role**, and each role has privileges **only on its own schema**. `REVOKE CREATE ON SCHEMA public FROM PUBLIC`. A query from checkout against `catalog.*` fails with a permission error.
- No cross-schema joins, foreign keys or views. If a service needs another's data, it calls the API or keeps its own copy from events.
- Each service runs its own Flyway migrations against its own schema.
- Moving a schema from `pg-main` to its own instance later = dump the schema, start an instance, change that service's `DB_URL`. No code change. (The catalog is the next candidate if browsing load competes with checkout.)

**Why catalog and inventory don't share a database even though they're "about the same products":** the catalog holds a copy built from events and shaped for browsing; inventory holds the truth. Browsing is 10–100x the reserve traffic, and the inventory database's connections are what break first at 10x (ADR 0002). Sharing would put the heaviest reader next to the most contended writer and remove the reason for CQRS.

### D2. Trust between client and services: the gateway checks, services trust the gateway

- Clients send `Authorization: Bearer <JWT>` (HS256, signed by the gateway with `JWT_SECRET`, short expiry).
- The **gateway** validates the token on every `/api/**` route except `/api/eval/setup` and `/api/payments/webhook`, strips any incoming `X-User-Id`, and forwards the verified one as `X-User-Id`, with `X-Correlation-Id`.
- **Services trust `X-User-Id`** and use it for object-level authorization (a user can only check out their own reservation and read their own orders: query by id **and** owner, returning 404 otherwise).
- This is safe **only because services are unreachable from outside**: in docker compose only Caddy (443) and the gateway behind it are published; services, Postgres, Redpanda and Redis listen on the internal network only.
- The payment webhook is authenticated by its **HMAC signature**, not a JWT (ADR 0003).
- If services ever became reachable from other networks or teams, this changes to per-service token checks or mTLS.

### Runtime

```mermaid
flowchart LR
  C[Client / k6] --> CADDY[Caddy :443] --> GW[gateway<br/>JWT · rate limit · waiting room · sold-out flag]
  GW --> CAT[catalog-service]
  GW --> INV[inventory-service]
  GW --> CHK[checkout-service]
  CHK --> PAY[payment-mock]
  PAY -. signed webhook .-> GW
  INV -- outbox --> BUS[(Redpanda)]
  CHK -- outbox --> BUS
  BUS --> CAT
  BUS --> INV
  BUS --> CHK
  BUS --> NOTIF[notification-worker]
  GW --- R[(Redis)]
  CAT --- R
  INV --- PGI[(pg-inventory)]
  CAT --- PGM[(pg-main:<br/>catalog · checkout · notification)]
  CHK --- PGM
  NOTIF --- PGM
  subgraph internal network only
    CAT
    INV
    CHK
    PAY
    NOTIF
    BUS
    R
    PGI
    PGM
  end
```

Infrastructure: Postgres 16 (x2), Redpanda (ADR 0004), Redis, Caddy (HTTPS), Prometheus + Grafana + Loki (M7). The AI ops MCP server (M7) is a small extra process added late.

Stack: Java 21, Spring Boot 4.2, virtual threads on, Maven multi-module repo, one Docker image per service.

## Alternatives considered

- **Modular monolith.** Fastest to build and run, but the brief scores "clear service boundaries" and needs 3+ services. Rejected.
- **One Postgres instance, schema per service.** Cheapest, but the inventory hot path would share CPU and I/O with everything else. Rejected for inventory; kept for the low-risk services.
- **A separate instance for every service.** Strongest isolation; about 4x the database memory on one VM for little gain on the low-risk services. Kept as the path to take one service at a time if measurements show contention.
- **Catalog and inventory sharing a database.** Rejected: see D1.
- **Every service re-validates the JWT.** Defence in depth, but more code and CPU per request for no gain while services are on an internal network. Rejected for now (see D2's last point).
- **Payment handling inside checkout.** Fewer moving parts, but the brief wants a mock provider with delayed, signed webhooks; a separate process makes the asynchrony real and testable.

## Consequences

- Good: every question maps to one owner (stock → inventory, order state → checkout, views → catalog, identity → gateway).
- Good: the reserve path has dedicated database resources; the catalog serves from its own read model and cache, so it stays up when inventory is slow (M5).
- Cost: two Postgres instances plus about 6 JVMs on one VM. Mitigation: small Postgres buffers, `mem_limit` per container, virtual threads instead of large thread pools; measured after the first deploy (Tue). Revisit if the VM is capped at 8 GB.
  - **Measured 2026-12-21, idle after first deploy (m7i-flex.large, 7.6 GB):** 1.6 GB used, 5.9 GB available, swap unused. JVMs 120–205 MB each (limit 512 MB), Postgres 86 + 50 MB, Redpanda 161 MB, Redis 3 MB, Caddy 14 MB. Re-measure under the load test (Sat).
- Cost: cross-service flows are eventually consistent (catalog lags inventory by about a second). Allowed by M4.
- Cost: service security depends on network isolation; one wrongly published port breaks D2. The compose file publishes only Caddy on the VM, and this is checked in the deploy step.
- Risk: the gateway is a single entry point and a 10x bottleneck; it's stateless, so it scales out behind Caddy if needed.

## As built (2026-12-27)

The boundaries and data ownership above are unchanged. These details differ from the plan:

- **Redis holds no data.** The catalog cache (DECISIONS #91) and the gateway's rate limiter (#96) are in process memory, because each service runs as one instance. Redis is deployed and is where this state moves when a service scales out (OPTIMIZATIONS O16, O18). User tokens are self-contained JWTs.
- **The waiting room and the sold-out hint live in inventory**, not the gateway (ADR 0005).
- **payment-mock calls checkout directly** on the internal network. The webhook route through the gateway also exists, for an external provider.
- **payment-mock keeps its payments in `pg-main`**, in its own schema with its own role (#119).
