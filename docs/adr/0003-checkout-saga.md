# ADR 0003: Checkout saga (orchestration) and idempotency

- Status: **Accepted** (2026-12-21) with one open item (webhook payload format, see the end). Drafted by Claude; D3 (orchestration) and D4 (payment-mock behaviour, bounded retries) decided by Dhanvin.
- Deciders: Dhanvin

## Context

Checkout spans three owners: inventory (the reservation), payment-mock (money) and checkout (the order). There is no distributed transaction across them. The brief requires: reserve → payment (delayed, signed, sometimes failing webhooks) → confirm, compensation on failure and timeout, "idempotent everywhere", and no double charge or double confirm (15 points).

## Decision

### D3. An orchestrated saga, with `checkout-service` as the orchestrator

 The order row is the saga's state; every step is driven by an event or a webhook, and every state change is a conditional update (`UPDATE orders SET status = :new WHERE id = :id AND status = :expected`), so a duplicate or late message changes nothing.

### Order state machine

```mermaid
stateDiagram-v2
  [*] --> PAYMENT_PENDING: POST /api/checkout (reservation HELD)
  PAYMENT_PENDING --> PAID: webhook success (signature ok, first time)
  PAYMENT_PENDING --> FAILED: webhook failure → release reservation
  PAYMENT_PENDING --> EXPIRED: payment timeout → release reservation
  PAID --> CONFIRMED: inventory confirmed the reservation
  PAID --> REFUNDING: inventory says reservation already expired
  EXPIRED --> REFUNDING: success webhook arrives after expiry
  REFUNDING --> CANCELLED: refund done
  CONFIRMED --> [*]
  FAILED --> [*]
  EXPIRED --> [*]
  CANCELLED --> [*]
```

### Flow

1. `POST /api/checkout` with `Idempotency-Key`:
   - Look up `(user_id, idempotency_key)`. Same key + same request hash → return the stored response. Same key + different body → 422. In progress → 409.
   - **One order per reservation:** `orders.reservation_id` is UNIQUE. A second checkout of the same reservation with a *different* Idempotency-Key hits the constraint and gets the existing order back (200) instead of a second order and a second charge. The idempotency key protects retries of one request; this constraint protects the reservation itself.
   - Check the reservation is HELD and belongs to the user (sync call to inventory; object-level authorization, see the 12-15 BOLA lesson).
   - In one transaction: insert order `PAYMENT_PENDING` + idempotency record + outbox `OrderCreated`.
   - Ask payment-mock to create a payment with **our order id as the payment's idempotency key**, so a retried call never charges twice.
2. `POST /api/payments/webhook`:
   - Verify `X-Signature` = HMAC-SHA256(secret, `"<t>.<raw body>"`) over the **raw bytes**, constant-time compare, reject if `t` is older than 5 minutes (replay protection).
   - Dedupe by the provider's event id (unique constraint), then apply the conditional state update.
   - Always answer 2xx quickly once the event is stored, so the provider stops retrying.
3. Confirm/compensate via the broker: checkout writes `OrderPaid` / `OrderFailed` to its outbox; inventory consumes and confirms or releases the reservation, then emits `ReservationConfirmed` or `ReservationConfirmRejected` (it had already expired). Checkout moves to CONFIRMED or starts the refund.
4. Timeouts: a scheduled job finds `PAYMENT_PENDING` orders older than the **payment timeout (2 min)**. Before expiring one, it **asks payment-mock for the payment's status (reconciliation)**, because the webhook may have been lost after all retries:
   - SUCCEEDED → handle exactly as a success webhook (→ PAID).
   - FAILED → handle as a failure webhook (→ FAILED, release).
   - still PENDING → cancel the payment at the provider, then → EXPIRED, emit `OrderExpired` (release).
   A success webhook that still arrives after expiry moves the order EXPIRED → REFUNDING.
5. Refunds: payment-mock exposes `POST /internal/payments/{id}/refund`, idempotent on the payment id; checkout calls it from REFUNDING and moves to CANCELLED on success (retried with backoff until it succeeds).

### D4. Payment-mock behaviour and timers

We build the provider, so we choose how hard it is on our own system:

| Setting | Value | Why |
|---|---|---|
| Webhook delay | random 1–8 s | "delayed" webhooks (M3) |
| Failure rate | 20% of payments fail | exercises compensation |
| Duplicate delivery | 10% of webhooks sent twice | proves webhook idempotency instead of claiming it |
| Retries | until a 2xx, **at most 6 attempts**, waits 1, 2, 4, 8, 16 s between them (+ up to 20% jitter) | bounded: total retry window ≈ 31 s (corrected 12-23: 6 attempts have 5 waits; DECISIONS #51) |
| Payment timeout (checkout) | 2 min | longer than delay + full retry window (8 + 31 s), so a healthy system never times out a real payment |
| Reservation TTL (inventory) | 5 min | longer than the payment timeout, so the order expires and releases *before* the sweeper would, and the expiry race (ADR 0002 §6) only happens when something is really broken |

All values are env vars, so the load test can shorten them.

**Why a retry cap needs reconciliation:** with unbounded retries a webhook is eventually delivered; with a cap of 6, a checkout outage longer than about a minute means the provider gives up while the customer has been charged. Without step 4's status check, that order would expire and release the stock with the money taken and no refund. The cap bounds the provider's work; reconciliation makes the cap safe. (This is the standard pattern for webhooks: push for speed, pull for correctness.)

## Alternatives considered

- **Choreography** (each service reacts to the others' events, no orchestrator). Fewer central parts, but the order's state is spread across services and the compensation path is hard to see and explain. With one developer and a walkthrough, one visible state machine wins.
- **Synchronous HTTP for confirm/release.** Simpler and faster to build, but a dual write (update order + call inventory) unless wrapped in retries; and inventory being down would block checkout. Kept only for the read-only "is this reservation HELD?" check.
- **2PC / XA.** Not available across Postgres schemas, Redpanda and a third-party payment provider, and it blocks under failure. Rejected.

## Consequences

- Good: "no double charge" (payment keyed by order id), "no double confirm" (conditional updates + event dedupe), and an explicit refund path for the expiry race.
- Cost: `GET /api/orders/:id` becomes CONFIRMED a little after the webhook (one broker hop). Tests poll, so that's acceptable; measure the lag.
- Cost: reconciliation adds a status call per timed-out order; cheap, because it only runs for orders that exceed 2 minutes.

## Open item

- **Resolved 2026-12-23:** the brief gives only the `X-Signature` scheme, no body. Our body is camelCase `{eventId, type: payment.succeeded|payment.failed, paymentId, orderId, amount}`; the parser also accepts the snake_case aliases below. A correctly signed webhook for an unknown order gets **404**. Bad or missing signature → 401, checked before the body is parsed (DECISIONS #45–#47).
- ~~**Webhook payload format (Dhanvin investigating, 2026-12-21).**~~ The brief defines `X-Signature` but not the JSON body. The evaluators may send their own signed webhooks; if their field names differ from ours, we'd reject real payments. If the portal has an example, match it exactly. If not: accept common aliases (`order_id`/`orderId`, `status`/`type`, `event_id`/`id`), document our schema in OpenAPI, and log rejected bodies (not secrets) so a mismatch is visible.
