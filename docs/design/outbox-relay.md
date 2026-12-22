# Design: the outbox relay

Implements ADR 0004 D6. Code: `inventory-service/.../outbox/` and `checkout-service/.../outbox/` (the same
class in both, DECISIONS #62). Tests: `checkout-service/.../outbox/OutboxRelayTest` (5),
`OutboxRelayRunnerTest`, `inventory-service/.../outbox/OutboxRelayTest`.

## 1. Problem

A business change (an order created, a hold confirmed) must also produce an event on the broker. Writing
to Postgres and then sending to Redpanda is a **dual write**: a crash between the two loses the event, and
sending first can announce a change that then rolls back.

## 2. Idea: the transactional outbox

The business transaction inserts the event into an `outbox` table: same database, same commit. The
event exists if and only if the change committed. A separate **relay** reads the table and publishes
it. The relay can crash and retry as often as it likes: the row stays there until it is marked as published.

```mermaid
sequenceDiagram
  participant API as request (checkout)
  participant DB as Postgres
  participant R as relay (every 100 ms)
  participant K as Redpanda
  API->>DB: BEGIN; INSERT orders; INSERT outbox; COMMIT
  R->>DB: BEGIN; pg_try_advisory_xact_lock → true
  R->>DB: SELECT ... WHERE published_at IS NULL ORDER BY id LIMIT 100
  R->>K: send × N (acks=all, idempotent producer)
  K-->>R: all acks
  R->>DB: UPDATE outbox SET published_at = now() WHERE id IN (...); COMMIT
```

## 3. Choices

| Choice | Why | Cost |
|---|---|---|
| Wait for **every ack before** marking rows | A row is only marked when the broker has it: **at-least-once** | A crash after the acks but before COMMIT re-sends the batch. Consumers dedupe on `event_id` (by design) |
| **One active relay** (advisory lock) | Two relays would publish the same key in parallel, so a consumer could see `OrderPaid` before `OrderCreated` | Throughput is one relay per service. That's enough: ~100 events per round trip |
| Lock is **transaction-scoped** | Released by COMMIT/ROLLBACK, and by the connection dropping if the JVM dies; no stuck leader | Holds a transaction across the broker call; bounded by the fail-fast timeouts (DECISIONS #66) |
| **id order**, `published_at IS NULL` (no high-water mark) | See §4 | One unpublished row blocks the rows behind it (O6) |
| Own scheduler, not `@Scheduled` | Independent of the sweeper's flag (DECISIONS #65) | ~40 lines of lifecycle code |

## 4. Why id order is a correct per-key order

A sequence (`BIGSERIAL`) hands out ids when the INSERT runs, not at commit. So ids can **commit out of
order**:

```
T1: BEGIN; INSERT outbox → id 10 ............................ COMMIT (t=3)
T2:        BEGIN; INSERT outbox → id 11; COMMIT (t=2)
relay at t=2.5 sees only id 11
```

- **Different keys:** harmless. The relay doesn't remember "the last id I sent"; it asks for every row with
  `published_at IS NULL`, so id 10 is sent on the next run. (A high-water-mark relay would skip id 10 forever.)
- **Same key:** can't happen. Every business transaction locks the aggregate row (the order or the
  reservation) *before* it inserts its outbox row, and holds the lock until commit. The next change to the same
  aggregate waits for that lock, so it gets a larger id **and** commits later.

## 5. Failure modes

| What fails | What happens | Test |
|---|---|---|
| Business transaction rolls back | Its outbox row never existed | `rolledBackEventDoesNotExist` |
| Broker down / rejects a send | Batch rolls back in ≤ 15 s; retried every 100 ms; `outbox.oldest.unpublished.age` grows | `failedSendRollsBack` |
| Two relay instances | One gets the lock, the other returns 0 | `concurrentRelaysPublishOnce` (without the lock: 1000 messages for 250 events) |
| Relay crashes after acks, before COMMIT | Batch re-sent: duplicates, same `event_id` | (by construction; consumers' dedupe, backlog item 9) |
| Poison row (e.g. > 1 MB payload) | Blocks its service's outbox until removed | O6 |

## 6. What each message looks like

- **Topic:** `order.events` (key `orderId`) or `inventory.events` (key `storeId:productId`). 6 partitions each.
- **Headers:** `event_id`, `event_type`. A consumer can dedupe or route without parsing the body.
- **Value:** the JSON envelope from `Outbox.append`: `event_id`, `event_type`, `event_version`, `occurred_at`,
  `aggregate_id`, plus the event's own fields.

## 7. Not done yet

- Inventory doesn't append any events yet: the TODOs in `JdbcReservationService` (reserve, release, confirm)
  are in Dhanvin's code (CLAUDE.md §3).
- JSON Schemas in `docs/events/` and a test that validates produced events (ADR 0004 D5).
- `correlation_id` on every event (M7).

## 8. Interview questions

1. Why not just send to Kafka after the commit? *(The dual write: what does a crash in between lose?)*
2. Your relay crashed after Kafka acked but before the UPDATE. What happens next, and who handles it?
3. Why one relay and not ten with `SKIP LOCKED`? What would break, and for which consumer?
4. Ids commit out of order. Why doesn't that reorder one order's events?
5. CDC (Debezium) vs polling: what do you gain and what do you pay on one 8 GB VM?
