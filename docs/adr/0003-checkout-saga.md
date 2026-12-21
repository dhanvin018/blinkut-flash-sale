# ADR 0003: Checkout saga (orchestration) and idempotency

- Status: Proposed (draft by Claude, 2026-12-21; Dhanvin owns the saga logic and must accept or change this)
- Deciders: Dhanvin

## Context

Checkout spans three owners: inventory (the reservation), payment-mock (money) and checkout (the order). There is no distributed transaction across them. The brief requires: reserve → payment (delayed, signed, sometimes failing webhooks) → confirm, compensation on failure and timeout, "idempotent everywhere", and no double charge or double confirm (15 points).

## Decision

**An orchestrated saga, with `checkout-service` as the orchestrator.** The order row is the saga's state; every step is driven by an event or a webhook, and every state change is a conditional update (`UPDATE orders SET status = :new WHERE id = :id AND status = :expected`), so a duplicate or late message changes nothing.

### Order state machine (draft: confirm it against your ADR 0002 answers)

```mermaid
stateDiagram-v2
  [*] --> PAYMENT_PENDING: POST /api/checkout (reservation HELD)
  PAYMENT_PENDING --> PAID: webhook success (signature ok, first time)
  PAYMENT_PENDING --> FAILED: webhook failure → release reservation
  PAYMENT_PENDING --> EXPIRED: payment timeout → release reservation
  PAID --> CONFIRMED: inventory confirmed the reservation
  PAID --> REFUNDING: inventory says reservation already expired
  REFUNDING --> CANCELLED: refund done
  CONFIRMED --> [*]
  FAILED --> [*]
  EXPIRED --> [*]
  CANCELLED --> [*]
```

### Flow

1. `POST /api/checkout` with `Idempotency-Key`:
   - Look up `(user_id, idempotency_key)`. Same key + same request hash → return the stored response. Same key + different body → 422. In progress → 409.
   - Check the reservation is HELD and belongs to the user (sync call to inventory; object-level authorization, see the 12-15 BOLA lesson).
   - In one transaction: insert order `PAYMENT_PENDING` + idempotency record + outbox `OrderCreated`.
   - Ask payment-mock to create a payment with **our order id as the payment's idempotency key**, so a retried call never charges twice.
2. `POST /api/payments/webhook`:
   - Verify `X-Signature` = HMAC-SHA256(secret, `"<t>.<raw body>"`) over the **raw bytes**, constant-time compare, reject if `t` is older than 5 minutes (replay protection).
   - Dedupe by the provider's event id (unique constraint), then apply the conditional state update.
   - Always answer 2xx quickly once the event is stored, so the provider stops retrying.
3. Confirm/compensate via the broker: checkout writes `OrderPaid` / `OrderFailed` to its outbox; inventory consumes and confirms or releases the reservation, then emits `ReservationConfirmed` or `ReservationConfirmRejected` (it had already expired). Checkout moves to CONFIRMED or starts the refund.
4. Timeouts: a scheduled job moves `PAYMENT_PENDING` orders older than the reservation TTL to EXPIRED and emits `OrderExpired` (release).

## Alternatives considered

- **Choreography** (each service reacts to the others' events, no orchestrator). Fewer central parts, but the order's state is spread across services and the compensation path is hard to see and explain. With one developer and a walkthrough, one visible state machine wins.
- **Synchronous HTTP for confirm/release.** Simpler and faster to build, but a dual write (update order + call inventory) unless wrapped in retries; and inventory being down would block checkout. Kept only for the read-only "is this reservation HELD?" check.
- **2PC / XA.** Not available across Postgres schemas, Redpanda and a third-party payment provider, and it blocks under failure. Rejected.

## Consequences

- Good: "no double charge" (payment keyed by order id), "no double confirm" (conditional updates + event dedupe), and an explicit refund path for the expiry race.
- Cost: `GET /api/orders/:id` becomes CONFIRMED a little after the webhook (one broker hop). Tests poll, so that's acceptable; measure the lag.
- Open: what TTL? It must be longer than the slowest webhook delay plus retries, or most late payments become refunds. Decide after reading the payment-mock's delay settings.
