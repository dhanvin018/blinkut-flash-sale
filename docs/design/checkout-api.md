# Checkout API: idempotent checkout, orders, payment webhook

Implements ADR 0003 steps 1-2 (backlog items 3-4). Built by Claude in build mode, 2026-12-23.
The saga's state transitions after PAYMENT_PENDING are Dhanvin's (item 6), through `PaymentEventHandler`.
Decisions: DECISIONS #53-#60. Tests: `CheckoutApiTest` (11), `PaymentWebhookTest` (5), `SignatureVerifierTest` (5),
`WebhookPayloadParserTest` (4), gateway `GatewayAuthTest` (+2), inventory `ReserveApiTest` (+1).

## 1. Flow
```mermaid
sequenceDiagram
  participant C as Client
  participant G as Gateway
  participant K as checkout
  participant I as inventory
  participant P as payment-mock
  C->>G: POST /api/checkout {reservation_id} + Idempotency-Key + JWT
  G->>K: + X-User-Id (from the token only)
  K->>K: claim key (INSERT ... ON CONFLICT, autocommit)
  K->>I: GET /internal/reservations/{id} (live? mine?)
  K->>K: tx: order (UNIQUE reservation_id) + outbox OrderCreated + key COMPLETED with the reply
  K->>P: POST /internal/payments {orderId, amount} (idempotent on orderId)
  K-->>C: 201 {id, status: PAYMENT_PENDING, ...}
  P->>G: POST /api/payments/webhook + X-Signature (no JWT, permitAll)
  G->>K: raw body, byte for byte
  K->>K: verify HMAC → parse → order exists → tx: payment_events (dedupe) + saga.onPaymentEvent
  K-->>P: 200 (duplicate: true|false)
```

## 2. Two layers of "no double order"
| Layer | Protects | Mechanism |
|---|---|---|
| Idempotency-Key | retries of **one request** | `(user_id, key)` primary key; stored reply replayed byte for byte; different request → 422; running → 409 |
| `orders.reservation_id UNIQUE` | the **reservation**, whatever the key | `INSERT ... ON CONFLICT DO NOTHING`; a second key gets the existing order (200) |
| Payment create keyed by order id | the **charge** | payment-mock returns the same payment for the same order |

## 3. Idempotency-Key details
- The claim is its own autocommitted INSERT, so a concurrent retry sees it immediately (→ 409), instead of
  waiting on an uncommitted row.
- IN_PROGRESS is a **lease** (30 s): a request that crashed mid-way doesn't lock its key forever.
- The final reply is stored **in the same transaction** as the order + outbox row: either all three exist or none.
- Deterministic answers (201/200/404/409) are stored and replayed. A transient failure (inventory down → 503)
  **releases** the key, so the retry does the work.
- The request hash is over a canonical form (`reservation_id=<uuid>`), so JSON whitespace doesn't make a retry a "different request".

## 4. Webhook order of checks
1. **Signature** over the raw bytes (`byte[]` body, never a parsed object), `t` within ±5 min, constant-time compare,
   any of several `v1` → else **401**. Nothing is parsed before this.
2. **Body**: camelCase (ours), snake_case and `data.object` wrappers accepted; outcome words like
   `payment.succeeded`, `success`, `paid`, `failed`; no event id → `sha256:<body hash>` → else **400** (logged, 300-char preview).
3. **Order exists** → else **404** (DECISIONS #47).
4. **One transaction**: `payment_events` insert ON CONFLICT DO NOTHING; only a new event calls the saga, in the same
   transaction (dedupe and effect commit together: the **inbox pattern**) → **200**, duplicate or not.

## 5. Gateway
- Routes: `POST /api/checkout`, `GET /api/orders/{id}`, `POST /api/payments/webhook` → checkout.
- The webhook is `permitAll` (signed instead). Found while testing: on a `permitAll` route Spring's
  `AnonymousAuthenticationToken` reports `isAuthenticated() == true` with the name `anonymousUser`, and the filter
  forwarded `X-User-Id: anonymousUser`. Fixed: only a `JwtAuthenticationToken` sets the header (DECISIONS #53).

## 6. Failure modes
| Failure | Result |
|---|---|
| inventory down | 503, key released, client retries |
| payment-mock down | order created (201), no `payment_id`; the saga's timeout job reconciles (item 6) |
| crash after the key claim, before the order | key IN_PROGRESS → 409 until the 30 s lease expires, then retry works |
| webhook for an order created in another environment | 404 |
| saga not implemented yet | events stored with `processed_at IS NULL`; processed when the saga lands |

## 7. Mutation checks
- No timestamp window → the 400-s replay is accepted → 2 tests fail.
- Every request owns its key → 3 tests fail (replay, 422, concurrent).

## 8. For Dhanvin's saga (item 6)
- Implement `PaymentEventHandler.onPaymentEvent` and delete `NotYetImplementedSaga`. You're inside the webhook's
  transaction: guarded `UPDATE orders ... WHERE status = 'PAYMENT_PENDING'`, outbox `OrderPaid` / `OrderFailed`,
  `UPDATE payment_events SET processed_at = now()`.
- A success for an order that is already EXPIRED → REFUNDING (ADR 0003). A failure for a PAID order → ignore.
- The timeout job: orders with `payment_id IS NULL` never reached the provider: safe to expire. With a payment id and
  a 404 from the provider: unknown, don't release (DECISIONS #52).

## 9. Interview questions
- Why two layers (key + unique reservation)? (Different clients, different keys, same reservation.)
- Why is the key claim autocommitted and not part of the order transaction?
- Why store 404/409 replies but release the key on 503?
- Why `byte[]` for the webhook body? Why a constant-time compare? What does `t` prevent?
- Why store the event and apply it in one transaction? (Inbox: a crash can't lose it, a duplicate can't apply it twice.)
