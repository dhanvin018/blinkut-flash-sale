# ADR 0007: Dead-letter topics and a replay tool (G2)

Status: proposed (2026-12-25, Claude in build mode; accepted when Dhanvin approves the PR). Implements the stretch goal in ADR 0004 D7.

## Context

When a consumer can't process an event, there are two bad choices: retry forever (every later event on that
partition waits) or skip it (the event is lost). Until now we retried for 5 minutes, then **skipped with only a
log line**. For `OrderPaid` that means a paid order that waits on a timer to be rescued; for a stock event, a
catalog that stays wrong until the next change.

## Decision

**After the retries, park the event in a dead-letter topic, move on, and let a person replay it once the cause is fixed.**

1. **One dead-letter topic per consumer:** `inventory-service.dlq`, `checkout-service.dlq`, `catalog-service.dlq`,
   `notification-worker.dlq`. `order.events` has two readers; with a shared `order.events.dlq` you couldn't tell
   who failed. One partition (order kept, volume tiny), 30 days (longer than the 7 of the source topics).
2. **Same retry policy as before** (DECISIONS #70): 0.5 s doubling to 10 s, up to 5 min; a malformed event goes
   to the dead-letter topic at once.
3. **Parked before skipped:** the offset moves on only after the broker accepted the dead letter. If that send
   fails, the event is retried, not dropped.
4. **Each dead letter says why:** headers `dlq-error` and `dlq-origin` (topic/partition@offset); the key and value are
   unchanged. Metric `consumer.dead_lettered{consumer, error}`, an ERROR log line, a dashboard panel.
5. **Replay = send it back to its original topic** (`deploy/dlq.sh list | replay | discard`), with the same key and
   `event_id`. Every reader of that topic sees it again; those that already handled it ignore it.
6. **The tool keeps a bookmark** (consumer group `dlq-tool.<consumer>`) and moves it only after the re-send is
   acknowledged. A crash in between sends twice, never zero times: **at-least-once**, like the relay.

## Why a late replay is safe

A replayed event arrives after newer events for the same key, so per-key order is broken on purpose. It's safe because:

| Reader | A repeat | A late event |
|---|---|---|
| inventory | `processed_events` | `confirm`/`release` only act on a HELD row; a late `OrderPaid` is rejected → refund |
| checkout | `processed_events` | saga transitions are guarded by the current state |
| catalog | version not newer → ignored | same |
| notification | primary key on `event_id` | one late message to the customer |

## Alternatives rejected

- **Automatic replay on a timer:** a poison event would loop forever and hide the bug. A person decides.
- **Retry topics (1 min, 10 min, ...):** don't block the partition, but break per-key order in normal operation, not only in repair.
- **A replay endpoint in every service:** four copies plus auth for something used rarely. `rpk` is already in the broker container.
- **A dead-letter table in Postgres:** useless in the most likely failure, when that database is down.

## Consequences

- A failing event still blocks its partition for up to 5 min: we prefer order over speed for blips.
- Replaying a malformed event without fixing the consumer just parks it again. `list` shows the reason first.
- Someone has to look: the metric and panel show it, but there is no pager.
- An outage longer than 5 min parks one event per partition at a time, each after its own 5 min; the backlog is
  worked off when the dependency returns.
