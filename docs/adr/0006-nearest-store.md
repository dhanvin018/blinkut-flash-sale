# ADR 0006: Fulfil from the nearest store that has stock (bonus)

Status: proposed (2026-12-25, Claude in build mode; accepted when Dhanvin approves the PR)

## Context

The brief's bonus: "Fulfil from the nearest store that has stock." With about 5 units per store and
product, a customer's closest store sells out in moments while one 2 km away still has units.

Constraints:
- `POST /api/cart/reserve` is a test hook and must keep answering **409** when that store is sold out.
- Zero oversell stays absolute (ADR 0002), and a retry must not take a second unit.
- The request must finish inside the gateway's 5 s read timeout (ADR 0005).

## Decision

### 1. A separate endpoint
`POST /api/cart/reserve-nearest {product_id, qty, lat, lng}` → `{reservation_id, store_id, distance_km}`.
201 new hold, 200 existing hold, 409 no store in range has stock, 429 + `Retry-After` when busy.
The result is an ordinary reservation, so checkout, saga, sweeper and events need no change.

### 2. Reading suggests, the guarded update decides
1. Plain read: up to 5 stores within 10 km with `available >= qty`, nearest first (haversine distance).
2. Try them in order with the **same guarded reserve** as ADR 0002. Sold out meanwhile → next store.
3. List used up → read again, at most 3 rounds.

The read can be stale. That can only cost an extra attempt, never an oversell.

### 3. One transaction per store, not one around the whole search
In one long transaction, an UPDATE that waited on store A and then found it sold out keeps A's row lock
until the end. Users near different stores visit them in different orders, so they could **deadlock**,
and hot rows would stay locked for the whole search.

### 4. One nearest hold per user and product, enforced by the database
The existing unique index is per (user, **store**, product). Not enough here:

| Time | Request A | Its retry B |
|---|---|---|
| T1 | store 1 is sold out, holds a unit at store 2 | |
| T2 | | someone's hold at store 1 expires: 1 unit is back |
| T3 | | reserves store 1 → **the same user holds two units** |

So reservations get a `nearest` flag and a second partial unique index on `(user_id, product_id) WHERE
status = 'HELD' AND nearest`. B's insert conflicts with A's, waits if A is uncommitted, and returns A's
hold. This is the same **claim-then-act** as ADR 0002 §7; a check in Java first would be check-then-act.

### 5. "Sold out" and "busy" are different answers
- 409 only when a fresh read finds no store in range with enough stock.
- 429 when a store's waiting room sheds us, 2 s have passed, or 3 rounds were all lost to other buyers.
  Stock may remain, so "sold out" would be a lie.
- A busy nearest store does **not** push the customer to a farther one: it still has stock, so it is
  still the right answer. Cost: we don't use this to spread load.

### 6. Store locations live in inventory
Table `store_location(store_id, lat, lng)`: the search joins locations to live stock, in one database.
Demo locations are set by `POST /api/eval/stores`, behind the same `EVAL_HOOKS_ENABLED` flag as the
setup hook, whose contract stays untouched. A store with no location is never picked.

## Alternatives rejected

- **`fallback: true` on `/api/cart/reserve`:** changes a graded contract, and the caller could get a
  different store than the one named.
- **Pick the store from the catalog read model:** a network hop to a copy that lags; the read above is
  as cheap and fresher.
- **PostGIS / geohash:** worth it for many thousands of stores. For 500, computing distances is fine.
- **Advisory lock per user and product:** works only if every code path remembers to take it; a unique
  index can't be forgotten.
- **Index including `available`:** every reserve would then update an index entry too (it stops Postgres
  **HOT updates** on the hottest row). We index `product_id` only.

## Consequences

- Straight-line distance, not road distance or delivery time.
- A retry from a new location returns the old hold until it expires.
- A user can have one nearest hold plus holds made directly at named stores: those are explicit choices.
- At 10x stores: a bounding-box filter first, then a spatial index.
