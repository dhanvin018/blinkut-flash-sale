# Architecture

The decisions behind every box are in `docs/adr/` (0001 boundaries, 0002 inventory consistency, 0003
checkout saga, 0004 broker and events, 0005 spike protection, 0006 nearest store, 0007 dead letters) and
`docs/DECISIONS.md`.

## Services and data

```mermaid
flowchart LR
  subgraph Internet
    C[Client / k6]
  end
  subgraph VM["EC2 VM (ap-south-1), docker compose"]
    CADDY[Caddy :443<br/>TLS, only public port]
    GW[gateway :8080<br/>JWT → X-User-Id<br/>per-user token bucket<br/>pooled upstream client]
    INV[inventory :8082<br/>guarded stock UPDATE<br/>holds + TTL sweeper<br/>waiting room, sold-out hint]
    CHK[checkout :8083<br/>Idempotency-Key<br/>webhook inbox<br/>saga + timers]
    CAT[catalog :8081<br/>stock read model<br/>event-evicted cache]
    PAY[payment-mock :8084]
    NOTIF[notification-worker :8085]
    BUS[(Redpanda<br/>order.events · inventory.events)]
    PGI[(pg-inventory<br/>stock, reservations, outbox)]
    PGM[(pg-main<br/>checkout · catalog · notification · payment schemas)]
    OBS[Prometheus · Loki · Alloy · Grafana<br/>loopback only, SSM port forward]
  end
  C --> CADDY --> GW
  GW --> INV & CHK & CAT
  CHK -->|create / status / cancel / refund| PAY
  PAY -.->|signed webhook, internal network| CHK
  INV --- PGI
  CHK --- PGM
  CAT --- PGM
  NOTIF --- PGM
  PAY --- PGM
  INV -->|outbox relay| BUS
  CHK -->|outbox relay| BUS
  BUS -->|order.events| INV
  BUS -->|inventory.events| CHK
  BUS -->|inventory.events| CAT
  BUS -->|order.events| NOTIF
```

- **Inventory has its own Postgres** so nothing else competes with the hot path (ADR 0001 D1).
- **Only the gateway is trusted with identity**: it validates the JWT and sets `X-User-Id`; services check
  ownership on every object (query by id **and** user, 404 otherwise).
- **No service reads another's tables.** State crosses boundaries only as HTTP calls (sync, read-only or
  idempotent) or events (async, through the outbox).
- **The payment mock calls checkout directly** on the internal network. The same endpoint is also public
  through the gateway, for an external provider; either way the HMAC signature is what authenticates it.
- **Caches and limits are in process memory** (catalog cache, rate limiter, sold-out hint, waiting room),
  because each service runs as one instance. Redis is deployed but holds no data yet; it is where this state
  moves when a service scales out (OPTIMIZATIONS O16, O18).

## The golden path: one order

```mermaid
sequenceDiagram
  autonumber
  participant U as Client
  participant G as gateway
  participant I as inventory
  participant K as checkout
  participant P as payment-mock
  participant B as Redpanda
  participant C as catalog
  U->>G: POST /api/cart/reserve
  G->>I: + X-User-Id, X-Correlation-Id
  I->>I: claim hold, UPDATE stock WHERE available >= qty, outbox StockReserved (one tx)
  I-->>U: 201 reservation_id
  I--)B: StockReserved (relay)
  B--)C: apply if version newer, evict cache
  U->>G: POST /api/checkout + Idempotency-Key
  G->>K: forward
  K->>I: GET /internal/reservations/{id} (live? mine?)
  K->>K: claim key, insert order PAYMENT_PENDING, store reply
  K->>P: create payment (keyed by order id)
  K-->>U: 201 {id, status: PAYMENT_PENDING}
  P--)K: POST /api/payments/webhook (1-8 s later, signed)
  K->>K: verify HMAC, store event once, PAYMENT_PENDING → PAID, outbox OrderPaid (one tx)
  K--)B: OrderPaid
  B--)I: confirm hold (guarded HELD → CONFIRMED, not expired), outbox ReservationConfirmed
  I--)B: ReservationConfirmed
  B--)K: PAID → CONFIRMED, outbox OrderConfirmed
  K--)B: OrderConfirmed → notification-worker
  U->>G: GET /api/orders/{id} → CONFIRMED
```

## Order states (the saga)

```mermaid
stateDiagram-v2
  [*] --> PAYMENT_PENDING: checkout
  PAYMENT_PENDING --> PAID: success webhook / reconcile
  PAYMENT_PENDING --> FAILED: failure webhook → release hold
  PAYMENT_PENDING --> EXPIRED: 2 min timeout (cancel payment first) → release hold
  PAID --> CONFIRMED: inventory confirmed
  PAID --> REFUNDING: inventory rejected (hold expired)
  PAID --> PAID: timer re-sends OrderPaid after 1 min
  FAILED --> REFUNDING: late success
  EXPIRED --> REFUNDING: late success
  REFUNDING --> CANCELLED: refund done
  CONFIRMED --> [*]
  CANCELLED --> [*]
```

Every non-final state has a timer (create retry, timeout + reconcile, PAID re-send, refund retry), so a lost
message delays an order but never strands money or stock.

## Consistency model

- **Strong** inside inventory's transaction: the guarded `UPDATE` plus `CHECK (available >= 0)` is the
  single source of truth for stock. Every gate in front (rate limit, waiting room, sold-out hint) may only
  say "no" or "not now", never sell (DECISIONS #95).
- **Eventual** everywhere else: the catalog, order status and notifications follow through events,
  usually within a second. The boundary is the transaction that writes the outbox row together with the
  state change (no dual writes).
- **At-least-once delivery, idempotent effects**: consumers dedupe in the same transaction as their effect;
  the catalog applies an event only if its version is newer, so duplicates, reordering and replays are safe.

## Deployment

Merge to `main` → GitHub Actions builds and tests → pushes images to GHCR → assumes an AWS role via OIDC →
SSM Run Command on the VM runs `deploy/remote-deploy.sh` (pull, `docker compose up -d`, wait for health).
No SSH, no long-lived keys; secrets live in SSM Parameter Store and are read on the VM at deploy time.
