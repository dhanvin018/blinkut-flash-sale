# ADR 0002: Inventory consistency model and reservation state machine

- Status: **Accepted** (2026-12-21). Decisions by Dhanvin after two review rounds; written up by Claude at his request; say-it-back drill passed about 5.5/7 (Q4 release mechanism and Q7 fixes to redo before the walkthrough).
- Deciders: Dhanvin

## Context

- The evaluators "hammer one product at one store": many concurrent `POST /api/cart/reserve {store_id, product_id, qty}` for the same `(store_id, product_id)`, after seeding it with `POST /api/eval/setup`.
- Required: zero oversell, 409 when sold out, reservations that expire after a TTL, confirm on payment, release on failure or timeout.
- Scale in the brief: 50,000 units of 20 products across 500 stores, so about 5 units per `(store, product)` row. A hot row sells out within the first few requests; after that, almost all traffic is "sold out".

## Decision

### 1. Data model: `available` is a stored column, changed only by guarded updates

```sql
stock(store_id, product_id, available INT NOT NULL CHECK (available >= 0),
      version BIGINT NOT NULL, PRIMARY KEY (store_id, product_id))

reservation(id UUID PK, user_id, store_id, product_id, qty INT CHECK (qty > 0),
            status TEXT,              -- HELD | CONFIRMED | RELEASED
            release_reason TEXT,      -- EXPIRED | CANCELLED | PAYMENT_FAILED
            created_at, expires_at)
```

Why stored, not computed (`total - SUM(held)`): computing it is **check-then-act**. Two transactions both read "1 left" and both insert a reservation. That's **write skew**, and Postgres's default READ COMMITTED (and REPEATABLE READ) doesn't prevent it. The result is two customers paying for one unit. The problem a computed value seemed to solve (abandoned carts blocking buyers) is solved by the **TTL**, not by computing.

`version` is not a concurrency guard. It's incremented on every stock change so events carry it, and the catalog read model can ignore stale or duplicate events (ADR 0004).

The `CHECK (available >= 0)` constraint is a last line of defence: if any code path is ever wrong, the database refuses the write instead of overselling.

### 2. Reserve: one guarded update, then the insert, in one transaction

```sql
UPDATE stock
   SET available = available - :qty, version = version + 1
 WHERE store_id = :s AND product_id = :p AND available >= :qty;
-- 1 row  → INSERT reservation (HELD, expires_at = now() + TTL) + outbox event, COMMIT → 201 {reservation_id}
-- 0 rows → ROLLBACK → 409 sold out
```

The guard is on **the invariant** (`available >= qty`), not on a version number. Concurrent updates to the same row queue on its row lock; when each one gets the lock, Postgres **re-evaluates the WHERE clause against the latest committed row**. So every request either takes stock that really exists or gets 0 rows. Nothing retries.

Java analogy: this is `AtomicInteger.updateAndGet` with the check inside the atomic step. A version-guarded update (`WHERE version = :v`) would be a `compareAndSet` loop: correct, but on a hot row 499 of 500 requests fail and retry, which is a retry storm.

### 3. The hot row

Every request for the flash product hits one row, so updates are serialised by its lock. Each transaction holds the lock until commit, roughly 0.5–2 ms, so **one row tops out at roughly 500–2,000 reserves/s** (to be measured with k6). That's acceptable here because each row holds only about 5 units: correctness matters far more than throughput, and the row sells out almost immediately.

After sell-out, the expensive part is the stream of requests that can only get a 409. These are rejected **before the database**: when a reserve gets 0 rows, inventory sets a "sold out" flag (Redis, short TTL, cleared by any release); the gateway answers 409 from the flag without a DB round trip.

### 4. Reservation states: two transitions, one of which gives stock back

```mermaid
stateDiagram-v2
  [*] --> HELD: reserve (stock taken)
  HELD --> CONFIRMED: payment confirmed (stock gone for good)
  HELD --> RELEASED: expired / cancelled / payment failed (stock returned)
  CONFIRMED --> [*]
  RELEASED --> [*]
```

There is no "requested" state: a reservation either exists (HELD) or the request got a 409. CONFIRMED and RELEASED are terminal. Only `HELD → RELEASED` returns stock.

### 5. Release (TTL sweeper, cancel, payment failure): guarded, so it can't happen twice

Releasing adds stock back. Releasing the same reservation twice would create **phantom stock**, and selling phantom stock is an oversell. So every release path uses the same guarded transition, and gives stock back only if the transition happened, in the same transaction:

```sql
UPDATE reservation SET status = 'RELEASED', release_reason = :reason
 WHERE id = :id AND status = 'HELD';
-- 1 row → UPDATE stock SET available = available + :qty, version = version + 1 ... + outbox event, COMMIT
-- 0 rows → already confirmed or released: do nothing
```

The sweeper picks expired reservations with `SELECT ... WHERE status = 'HELD' AND expires_at < now() ORDER BY expires_at LIMIT 100 FOR UPDATE SKIP LOCKED`, so several sweeper instances never work on the same rows, and even if they did, the guard above makes the second release a no-op.

### 6. The race: expiry vs. a late payment

Expiry and confirmation are both guarded updates on `status = 'HELD'`; **whichever commits first wins**, and the other updates 0 rows.

- Confirm wins: `UPDATE reservation SET status = 'CONFIRMED' WHERE id = :id AND status = 'HELD'` → 1 row. The sweeper later finds nothing to do. No refund.
- Expiry wins: the confirm updates **0 rows**. Inventory emits `ReservationConfirmRejected`; checkout moves the order to REFUNDING and refunds (ADR 0003). The unit may already be in someone else's cart, so the late payment must never take it back.

There is no separate "check the status, then decide" step: that would be check-then-act again. The result of the guarded update **is** the decision.

To make this rare rather than common, the TTL is longer than the payment provider's slowest webhook delay plus retries (exact value set after reading the payment-mock settings; default 5 minutes, configurable).

### 7. Retried reserve calls: at most one HELD reservation per user and item

The contract has no Idempotency-Key on reserve, so a client that times out and retries would otherwise get a second hold and lock up stock until the TTL.

```sql
CREATE UNIQUE INDEX one_hold_per_user_item
    ON reservation (user_id, store_id, product_id) WHERE status = 'HELD';
```

A retry hits the index; inventory returns the **existing** reservation_id with 200 instead of taking stock again. Cost: a user can't hold two separate reservations for the same item at the same store. Acceptable for a flash sale (and arguably desirable).

### 8. Consistency model

**Stock counts and reservation states are strongly consistent:** every change is a single-row guarded update in one transaction on one Postgres primary, so every reader of the inventory database sees one order of events. **Everything outside the inventory service is eventually consistent** through the outbox: the catalog's displayed stock lags by about a second, and order status lags the payment webhook by one broker hop. **The boundary is the inventory transaction that writes the outbox row.** The catalog may briefly show "in stock" for something that's sold out; the reserve call is always the authority.

## Alternatives considered

- **Computed availability** (`total - SUM(held)`): write skew under READ COMMITTED, so it oversells (see 1). Rejected.
- **Version-guarded optimistic locking** (`WHERE version = :v`): correct but causes a retry storm on a hot row (see 2). Rejected.
- **`SELECT ... FOR UPDATE`, then `UPDATE`:** correct, but the lock is held across two round trips plus application code, so the hot row's throughput drops. The single guarded `UPDATE` does the same job in one statement. Rejected.
- **Redis `DECR` / Lua script as the source of truth:** fast, but (a) two sources of truth to reconcile with Postgres, and (b) with the usual AOF fsync every second, a crash can lose the last second of decrements, and after a restart we oversell. Redis is used only in front of the database (sold-out flag, rate limits), never as the owner of stock. Rejected as the source of truth.

## Consequences

**Gained**
- Zero oversell by construction: the invariant is checked inside the same atomic statement that changes it, with a `CHECK` constraint as a backstop. No locks held across round trips, no retries.
- Easy to test and to explain: one concurrency test (N threads reserving one row with K units → exactly K succeed, N−K get 409, `available` ends at 0) proves it.
- One rule covers every release path (expiry, cancel, payment failure), so the late-payment race resolves itself.

**Costs**
- One hot row handles roughly 500–2,000 reserves/s; requests for it are serialised.
- Every code path that changes stock MUST use a guarded update. One unguarded path means phantom stock or oversell. This is enforced by keeping all stock changes in one repository class with tests for each path.
- Late payments after expiry become refunds: a worse experience for that customer, but never an oversell.
- The catalog can show stale stock for about a second.

**What breaks first at 10x**
Thousands of requests per second queue on one row's lock, and **each waiting request holds a database connection**. The pool has 10 connections, so request 11 waits for a connection, latency climbs, the gateway times out, and clients retry, adding load. **The connection pool runs out because of lock waits on the hot row.** Changes at 10x:
1. Reject sold-out requests before the database (the sold-out flag, already in this design).
2. Limit how many requests per hot row reach the database at once; above that, answer 429 with Retry-After (backpressure, M5).
3. Split a hot product's stock across several rows ("bucketed stock", e.g. 4 rows of 2,500) and reserve from any bucket with stock, so several transactions proceed in parallel.

## Say-it-back drill (for the walkthrough)

Answer each out loud in under 30 seconds, without reading:
1. Why is `available` stored and not computed?
2. What exactly stops two requests from taking the last unit?
3. Why not a version check?
4. What happens if a reservation is released twice, and what prevents it?
5. A payment arrives 1 ms after the reservation expired. Walk through it.
6. What's your consistency model, in one sentence?
7. What breaks first at 10x, and what would you do?
