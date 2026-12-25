# Checkout saga: transitions, consumers, timers

Implements ADR 0003 steps 2-5 (backlog items 6, 7, 9). Code by Claude in build mode, 2026-12-23, at
Dhanvin's request ("continue building today's goals"). Read with `outbox-relay.md` (how events leave).

## 1. Problem

Three owners, no shared transaction: the order (checkout), the hold (inventory), the money (provider).
Messages arrive late, twice, or never. The saga must guarantee:

1. a paid customer ends up with the unit (CONFIRMED) **or** their money back (CANCELLED after a refund);
2. no unit is sold twice, and no payment is applied twice;
3. no order stays undecided forever because a webhook was lost.

## 2. The flow

```mermaid
sequenceDiagram
  participant P as payment-mock
  participant C as checkout (orchestrator)
  participant K as broker
  participant I as inventory
  P->>C: webhook payment.succeeded (signed)
  Note over C: tx: payment_events row + PAYMENT_PENDING→PAID + outbox OrderPaid
  C-->>K: relay publishes OrderPaid (key = order id)
  K-->>I: OrderPaid
  Note over I: tx: processed_events row + confirm() + outbox ReservationConfirmed / ConfirmRejected
  I-->>K: relay publishes the reply (key = reservation id)
  K-->>C: ReservationConfirmed
  Note over C: tx: processed_events row + PAID→CONFIRMED + outbox OrderConfirmed
```

Failure paths:

| Trigger | Checkout | Inventory |
|---|---|---|
| `payment.failed` | PAYMENT_PENDING → FAILED, `OrderFailed` | release(PAYMENT_FAILED) |
| 2 min with no outcome (timeout job) | ask the provider (reconcile): SUCCEEDED/FAILED → as the webhook; PENDING → **cancel first**, then → EXPIRED, `OrderExpired` | release(CANCELLED) |
| inventory says the hold is dead | PAID → REFUNDING → refund job → CANCELLED, `OrderCancelled` | nothing (already released, or the sweeper will) |
| success after EXPIRED / FAILED | → REFUNDING → refund → CANCELLED (never revived: the unit may be resold) | nothing |

## 3. The rules that make it safe

- **Guarded transitions** (`OrderRepository.transition`): `UPDATE ... WHERE id = :id AND status IN (:from)
  RETURNING`. Two racers on one order: the second waits for the row lock, re-checks the WHERE, gets no
  row. The event is written only if the row changed, in the same transaction. Mutation check: drop the
  guard → 4 of 11 saga tests fail, including the race test.
- **Idempotent consumers**: `processed_events` row + effect + reply in one transaction. Mutation check: no
  dedupe → a redelivered `OrderPaid` emits a second reply (`paidConfirms` fails).
- **Inbox for webhooks**: the event row and its transition commit together. The **inbox drain** applies any
  row left unprocessed for >10 s (a crash between the two can't happen, but events stored by the pre-saga
  placeholder on prod can).
- **Cancel before expire**: the job cancels a PENDING payment at the provider before expiring the order.
  Once CANCELLED, a success can't arrive, so expiry can't strand money. If the provider's outcome wins
  the race, the 409 carries that outcome and it is applied instead. Mutation check: skip the cancel →
  `timeoutCancelsThenExpires` fails.
- **Reconciliation through the inbox**: the provider's answer is stored as payment event
  `reconcile:<payment>:<outcome>`, so the same dedupe applies to webhook and poll.
- **No lock over HTTP**: jobs call the provider outside any transaction, then apply the decision in a short
  transaction through the guarded transition. A webhook racing the job is decided by whoever commits first.
- **Every non-final state has a timer** (2026-12-24, DECISIONS #81-#82): PAYMENT_PENDING (payment
  create retry, then timeout + reconciliation), PAID (`OrderPaid` re-sent after 1 min without a reply;
  inventory answers idempotently), REFUNDING (refund retried until REFUNDED).
- **Pivot = inventory's confirm.** Before it, compensate (release, refund); after it (CONFIRMED), nothing
  is undone. A refund is retried until the provider says REFUNDED; the order is never CANCELLED before that.

## 4. Job queue fairness

The jobs pick "status X, least recently touched first, limit 50" (`staleInStatus`, index
`orders_saga_queue`). An order a job can't decide (provider down, payment unknown) gets `updated_at`
bumped, so it moves to the back: a few stuck orders can never starve the batch. The cost: an undecided
order is retried after one timeout (2 min) or `refund-retry` (10 s), not every tick.

## 5. Consumer failures

`DefaultErrorHandler`: retry with backoff (0.5 s doubling to 10 s, up to 5 min) while the partition waits,
which keeps per-key order. A malformed event (bad JSON, missing field, bad UUID) at once, and any other after
5 minutes of failures, is parked in the consumer's dead-letter topic (`malformedEventDoesNotBlock`,
`DeadLetterTest`); `deploy/dlq.sh` replays it (ADR 0007).

## 6. Known limits

- **A payment the provider doesn't know** (404) means "money unknown": the order stays PAYMENT_PENDING or
  REFUNDING with an error log and is retried forever (DECISIONS #52). payment-mock no longer forgets on a
  deploy (#119), so this needs a person when it happens; there is no "manual review" state yet (O7).
- **Payment create retry stops at the first failure** per tick (provider down: one timeout per tick,
  not one per order). An order the provider always rejects blocks newer ones until it ages out (O10).
- **One checkout instance**: jobs have no leader election. Two at once stay correct (guards, idempotent
  provider calls), just wasteful.
- **CONFIRMED lags PAID by two broker hops and two relay polls** (~0.3 s idle). `GET /api/orders/:id`
  shows PAID in between.

## 7. Interview questions

1. A success webhook and the timeout job hit the same order in the same millisecond. Walk through both
   interleavings. (`webhookRacingTimeoutNeverLosesMoney`)
2. Why cancel at the provider before expiring, and what if the cancel returns 409?
3. The customer paid but inventory rejects. Why REFUNDING and not "re-reserve"?
4. Why is the reply event written by the consumer and not by `confirm()`? (Same transaction either way;
   the consumer knows the order id and owns the reply's shape.)
5. What breaks if `processed_events` is written in a separate transaction from the effect?
