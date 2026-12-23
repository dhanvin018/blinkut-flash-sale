# Event schemas (M1, M4)

Every event on the broker has a JSON Schema (draft 2020-12) in this folder. The tests use these same files:
producers check every outbox row they write, consumers check the events they are tested with
(`EventContract` in inventory and checkout tests, DECISIONS #93). Renaming a field breaks a build, not production.

## Envelope (every event)

| Field | Type | Meaning |
|---|---|---|
| `event_id` | UUID | Unique per event. Consumers dedupe on it (or on `version`, for stock). |
| `event_type` | string | One of the names below. |
| `event_version` | 1 | Schema version. A breaking change gets a new version, not an edit. |
| `occurred_at` | ISO-8601 instant | When the change committed in the producer. |
| `aggregate_id` | string | Same as the Kafka message key. |
| `correlation_id` | string, optional | The request that caused it (M7): search the logs with it. |

Extra fields are allowed (`additionalProperties: true`): a producer may add a field without breaking old consumers. Removing or renaming one is a breaking change.

## Topics and events

| Topic | Key (→ ordering) | Event | Producer → consumers | Meaning |
|---|---|---|---|---|
| `order.events` | `order_id` | [OrderCreated](OrderCreated.schema.json) | checkout → notification (ignored) | Order stored, PAYMENT_PENDING |
| | | [OrderPaid](OrderPaid.schema.json) | checkout → inventory | Payment succeeded: confirm the hold |
| | | [OrderFailed](OrderFailed.schema.json) | checkout → inventory, notification | Payment failed: release (PAYMENT_FAILED) |
| | | [OrderExpired](OrderExpired.schema.json) | checkout → inventory, notification | No outcome in time: release (CANCELLED) |
| | | [OrderConfirmed](OrderConfirmed.schema.json) | checkout → notification | Final: CONFIRMED |
| | | [OrderCancelled](OrderCancelled.schema.json) | checkout → notification | Final: refunded |
| `inventory.events` | `reservation_id` | [ReservationConfirmed](ReservationConfirmed.schema.json) | inventory → checkout | Hold became a sale (saga pivot) |
| | | [ReservationConfirmRejected](ReservationConfirmRejected.schema.json) | inventory → checkout | Could not confirm: refund |
| | `store_id:product_id` | [StockSet](StockSet.schema.json) | inventory → catalog | Absolute stock level (seed) |
| | | [StockReserved](StockReserved.schema.json) | inventory → catalog | A hold took units |
| | | [StockReleased](StockReleased.schema.json) | inventory → catalog | A hold gave units back |

## Rules

- **Delivery:** at-least-once (outbox + relay, ADR 0004). Every consumer is idempotent: `processed_events` in the same transaction (inventory, checkout), the `notifications` primary key (notification), or the stock `version` (catalog).
- **Ordering:** per key. All stock events of one item share the key `store_id:product_id`, so they land on one partition in commit order (the outbox row is written while the stock row lock is held).
- **Stock events carry the level after the change** (`available`, `version`), not only a delta, so the read model can drop old or repeated events and a replay can start from any `StockSet` (DECISIONS #89, #90).
- **Replay:** `deploy/replay-catalog.sh` empties the catalog copy and moves its consumer group to the start of `inventory.events`. Retention is 7 days.
