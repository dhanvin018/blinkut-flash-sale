# Payment mock: a provider that misbehaves on purpose

Implements ADR 0003 D4. Code: `payment-mock/`. Tests: `PaymentMockTest`, `PaymentMockFailureTest`,
`WebhookSignerTest` (13). Decisions: DECISIONS #45-#52. Built by Claude (build mode, 2026-12-23).

## 1. Problem
The brief wants checkout to survive a real payment provider: webhooks that arrive late, fail, arrive twice
or never. We build the provider, so we make it exactly that unreliable, and controllable from env vars.

## 2. Lifecycle
```mermaid
stateDiagram-v2
  [*] --> PENDING: POST /internal/payments (idempotent on orderId)
  PENDING --> SUCCEEDED: after 1-8 s, 80%
  PENDING --> FAILED: after 1-8 s, 20%
  PENDING --> CANCELLED: checkout cancels first (timeout)
  SUCCEEDED --> REFUNDED: POST .../refund
```
Every arrow is a guarded transition (`Payment.transition(from, to)`): it happens only from the expected
state, so cancel vs outcome and two refunds each have one winner. Same rule as the reservation table.

## 3. API (internal network only, never routed by the gateway)
| Call | Result |
|---|---|
| `POST /internal/payments {orderId, amount}` | 201 new PENDING payment; 200 same payment on a retry (**no double charge**); 422 same order, other amount; 400 invalid |
| `GET /internal/payments/{paymentId}` | status (reconciliation) |
| `GET /internal/payments/by-order/{orderId}` | status when checkout only knows the order |
| `POST /internal/payments/{id}/cancel` | 200 CANCELLED (now or before); 409 + status if the outcome won the race |
| `POST /internal/payments/{id}/refund` | 200 REFUNDED (now or before); 409 + status if it never succeeded |

## 4. Webhook
- Body (camelCase, DECISIONS #45): `{"eventId":"evt_…","type":"payment.succeeded|payment.failed","paymentId":"pay_…","orderId":"…","amount":49900}`.
- Header: `X-Signature: t=<unix s>,v1=<hex HMAC-SHA256(secret, "<t>.<raw body>")>`. The body bytes are built
  once and the same bytes are signed and sent (the receiver must verify the raw bytes, not re-serialised JSON).
- At-least-once: retried until a 2xx, at most 6 attempts, waits 1, 2, 4, 8, 16 s + up to 20% jitter (≈31 s).
  Each attempt is re-signed with a fresh `t`. 10% of events are delivered twice with the same `eventId`.
- After the last attempt it gives up, like a real provider. The payment stays SUCCEEDED, so checkout's
  reconciliation (`GET` status before expiring an order) still finds the money (**push for speed, pull for correctness**).

## 5. Choices
| Choice | Why | Rejected |
|---|---|---|
| Outcome drawn when the delay ends, not at create | A cancel can still win while PENDING, as with a real provider | Decide at create |
| Timer thread only keeps time; each HTTP call on its own virtual thread | A slow checkout never delays other webhooks | Blocking sends on the scheduler thread |
| In-memory state (`ConcurrentHashMap`, `putIfAbsent` for idempotent create) | A mock; no database to run | Postgres table |
| Body built by hand, `orderId` restricted to `[A-Za-z0-9_-]{1,64}` | No JSON escaping needed, signed bytes = sent bytes | Jackson (fine too, but one more thing to keep byte-stable) |
| Blank secret fails startup; prod compose `:?` guard | Never sign with "" or run with a missing secret | Default value |

## 6. Failure modes
- **Restart** forgets every payment: reconciliation gets 404 → checkout must treat it as "unknown", not
  "failed" (DECISIONS #52; saga item 6).
- **Checkout down longer than ≈31 s** → webhooks given up → reconciliation covers it (ADR 0003 step 4).
- **Clock skew** between services: `t` is checked within ±5 min by the receiver.

## 7. Settings (env)
`PAYMENT_WEBHOOK_URL` (default `http://checkout-service:8083/api/payments/webhook`), `PAYMENT_WEBHOOK_SECRET`
(required), `PAYMENT_DELAY_MIN`/`MAX` (1 s / 8 s), `PAYMENT_FAILURE_RATE` (0.2), `PAYMENT_DUPLICATE_RATE` (0.1),
`PAYMENT_WEBHOOK_MAX_ATTEMPTS` (6), `PAYMENT_WEBHOOK_BACKOFF` (1 s), `PAYMENT_WEBHOOK_TIMEOUT` (5 s).

## 8. Tests (mutation-checked)
Signed success webhook (HMAC recomputed in the test, plus a known answer computed in Python); idempotent create
and 422; retry until 2xx (3 attempts, same body); give up after max attempts; refund idempotent; cancel after
outcome → 409; validation; failed + duplicated webhook with one `eventId`; cancel before outcome → no webhook.
Removing the guard in `Payment.transition` fails 3 tests.

## 9. Interview questions
- Why must the receiver verify the raw bytes? (Re-serialising changes whitespace/order → different HMAC.)
- Why is `t` inside the signature? (Replay protection: a captured request can't get a fresh timestamp.)
- The provider gave up retrying but charged the customer. What saves you? (Reconciliation.)
- Why is create keyed by the order id? (A retried checkout must never create a second charge.)
