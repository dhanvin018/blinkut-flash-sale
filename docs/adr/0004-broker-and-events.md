# ADR 0004: Broker, topics, outbox and consumers

- Status: **Accepted** (2026-12-21). Drafted by Claude; D5 (JSON), D6 (polling relay) and D7 (replay now, DLQ as stretch) decided by Dhanvin.
- Deciders: Dhanvin

## Context

M4 requires an outbox (no dual writes), idempotent consumers, ordering per product, the read model updated within seconds, and replay from events. The walkthrough asks "why this broker?". Deployment is one VM with a tight memory budget.

## Decision

**Redpanda (Kafka API), single node, with a polling outbox relay in each producing service.**

### Topics

| Topic | Key | Producer | Consumers | Why this key |
|---|---|---|---|---|
| `inventory.events` | `storeId:productId` | inventory | catalog, checkout | Ordering per product per store (M4). One partition holds all events for one stock row. |
| `order.events` | `orderId` | checkout | inventory, notification | All steps of one saga in order |

6 partitions each, replication factor 1 (single node; stated as a limitation), retention 7 days so a consumer can be rebuilt from the topic (replay). **D5. Event format: JSON**, with a JSON Schema per event type in `docs/events/` and an `event_version` field. Compatibility rules (add optional fields only; never rename or remove; bump `event_version` for breaking changes) are enforced by review and a test that validates produced events against the schemas. Production answer for the walkthrough: Avro (or Protobuf) with Redpanda's built-in Schema Registry, so the BACKWARD compatibility check runs on every producer deploy instead of in review.

### Every event carries

`event_id` (UUID, the dedupe key), `event_type`, `occurred_at`, `correlation_id` (M7), `aggregate_id`, and for stock events the row's **`version`** and the new **`available`** count (state, not just a delta).

### D6. Outbox with a polling relay

- In the same transaction as the business change: `INSERT INTO outbox(id, topic, key, payload, created_at)`.
- A relay polls `SELECT ... ORDER BY id LIMIT 100 FOR UPDATE SKIP LOCKED`, publishes with `acks=all` and the idempotent producer, then marks rows sent. Delivery is **at-least-once**; duplicates are the consumers' problem by design.
- **One relay instance per service.** With two relays, `SKIP LOCKED` hands them different batches, and events for the same key can be published out of order, breaking per-product ordering. One relay (a scheduled task with a DB advisory lock so only one replica runs it) keeps publish order = commit order. The catalog's version rule would tolerate reordering anyway; checkout and inventory consumers would not.

### Consumers

- **Dedupe:** `processed_events(event_id PRIMARY KEY)` inserted in the same transaction as the effect. Already there → skip.
- **Read model (catalog):** apply a stock event only if `event.version > row.version`. This makes the projection idempotent *and* tolerant of replays, with no dedupe table needed.
- **Offsets** committed after the DB transaction commits (never before).
- **Failures (superseded by ADR 0007, 2026-12-25: dead-letter topics + replay tool built):** 3 retries with backoff. **D7:** the dead-letter topic `<topic>.dlq` + replay tool (G2) is a **stretch goal**; until then a poison event is logged with its offset and the consumer keeps retrying it (blocks that partition, which is visible on the lag metric).
- **Replay (D7, mandatory for M4):** `ops/replay-catalog.sh` stops the catalog consumer, truncates the projection, resets the consumer group to the earliest offset (`rpk group seek catalog-service --to start`), and restarts it; the version rule makes the rebuild safe even if it overlaps live traffic.

## Alternatives considered

- **Apache Kafka (KRaft).** Same API and semantics; heavier JVM footprint on an 8 GB VM. Redpanda keeps the Kafka client code identical, so switching later is a config change.
- **RabbitMQ.** Good for commands and routing; per-key ordering and replay from the log are not native (needs streams). Rejected because M4 wants both.
- **Redis Streams.** Light and already in the stack; weaker retention and consumer-group tooling, and Redis would become critical twice (cache and bus). Rejected.
- **Debezium CDC instead of a polling relay.** No polling lag and no relay code, but another JVM (Kafka Connect) and more setup. Polling at 100 ms is enough for "within seconds".

## Consequences

- Good: "why this broker" has a concrete answer: per-key ordering + replayable log + Kafka API, at a memory cost one VM can afford.
- Cost: replication factor 1 means losing the VM loses unconsumed events after the last disk sync. Acceptable for the round; production would be 3 brokers, RF 3, `min.insync.replicas=2`.
- Cost: the polling relay adds up to ~100 ms latency and DB load; measured in the load test.
