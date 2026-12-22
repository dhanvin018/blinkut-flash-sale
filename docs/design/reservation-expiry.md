# Reservation expiry: TTL sweeper and lazy expiry

- Implements: ADR 0002 §5 (release), §6 (expiry vs late payment). Decisions: `docs/DECISIONS.md` #31–#38. Concepts: Notion Day 2 page §9.
- Code: `inventory-service/.../reservation/ReservationSweeper.java`, `JdbcReservationService.tryReserve`.
- Spec: `ReservationSweeperTest` (4 tests), `ReservationConcurrencyTest` (release guarantees).
- Design: Dhanvin (2026-12-22, after review). Code: Claude, build mode.

## 1. Problem

A reserve takes stock and creates a HELD reservation with `expires_at = now() + TTL` (5 min). A customer who
abandons the cart never confirms or cancels, so without something reclaiming it, that stock is gone for
good: an **undersell**. With 5 units per hot row (brief: 50,000 units / 20 products / 500 stores), a handful
of abandoned carts sells a product out for real buyers.

Two separate questions:
1. **When is a hold dead?** At `expires_at`, exactly, whatever any background job is doing.
2. **When does its stock come back?** As soon as practical. This is a cost question, not a correctness one.

## 2. Idea: lazy expiry decides, the sweeper reclaims

| Who | Does what | Why |
|---|---|---|
| **Every reader of a hold** (reserve's existing-hold path, `confirm()`) | Treats `expires_at <= now()` as dead, regardless of `status` | Correctness must not depend on when a job runs (**lazy expiry**, like a cache entry's TTL checked on read) |
| **The sweeper** (every 2 s) | Moves expired HELD rows to RELEASED and returns their stock | Stock comes back even if nobody touches the hold again |

So a late sweeper costs **availability** (units sit unsellable for up to interval + drain time), never
**correctness** (no expired hold can be confirmed or handed back as live).

## 3. The sweep

```mermaid
sequenceDiagram
    participant S as Sweeper (every 2 s)
    participant R as reservation
    participant K as stock
    loop until a batch has fewer than 100 rows
        S->>R: BEGIN; SELECT id ... WHERE status='HELD' AND expires_at < now()<br/>ORDER BY expires_at LIMIT 100 FOR UPDATE SKIP LOCKED
        Note over S: sort the batch by (store_id, product_id)
        loop each expired hold
            S->>R: UPDATE ... SET status='RELEASED', reason='EXPIRED'<br/>WHERE id=:id AND status='HELD' RETURNING qty, store, product
            S->>K: UPDATE stock SET available = available + qty (must be 1 row)
        end
        S->>R: COMMIT (all locks released)
    end
```

Each choice and its reason:

| Choice | Reason | Rejected |
|---|---|---|
| `status = 'HELD'` in the WHERE | Only live holds; matches the partial index `reservation_held_by_expiry` (only HELD rows are in it, so the scan stays small however many released rows pile up) | No status filter: re-scans every terminal row forever |
| `expires_at < now()` | The column is stored and indexed | `created_at + ttl > now()`: backwards (selects live holds) and not indexable |
| `ORDER BY expires_at LIMIT 100`, loop | **Bounded batches**: short transactions, few locks; oldest first; drains any backlog | All expired rows at once: after a flash sale that's thousands of locks in one long transaction, and every `confirm()` on them waits |
| `FOR UPDATE SKIP LOCKED` | A second sweeper takes the *next* rows instead of queueing; never waits on a row a confirm/release is changing right now (**table as a work queue**) | Plain `FOR UPDATE`: sweeper 2 blocks, then finds nothing (the rows are RELEASED by then) |
| SELECT + releases in **one transaction** | A row lock lasts until the transaction ends; if the SELECT commits alone, its locks are gone before the releases | SELECT, commit, then per-row transactions: another sweeper picks the same rows (harmless thanks to the guard, but duplicate work) |
| Reuse `release()` per row | One tested restock path; one event per reservation later (outbox) | Set-based `UPDATE ... RETURNING` + grouped stock update: faster, but a second copy of the restock logic. Kept as the fix if the backlog is ever slow (OPTIMIZATIONS) |
| Sort the batch by `(store_id, product_id)` | **Consistent lock order**: each release locks a stock row until COMMIT; two sweepers going A→B and B→A deadlock | Expiry order: the spec hits `deadlock detected` 3 runs out of 3 |
| Every 2 s (`fixedDelay`) | An empty sweep is one index probe; worst-case lag ≈ 2 s + drain time | Delay queue (Redis sorted set, per-hold timers): another moving part for a problem lazy expiry already solved |

## 4. Correctness: why nothing can be released twice

**Guards give correctness, locks give efficiency.** The only statement that returns stock is guarded:

```sql
UPDATE reservation SET status = 'RELEASED', release_reason = :reason
 WHERE id = :id AND status = 'HELD'   -- the status is the "version"
```

Any number of sweepers, cancels or payment failures can race on the same id. The first one to commit
changes 1 row and restocks in the same transaction. Every other one waits for the row lock, re-checks the
WHERE against the committed row (Postgres EvalPlanQual), sees RELEASED or CONFIRMED, changes 0 rows and
returns `false`. `SKIP LOCKED`, batching and sorting only decide how much work is wasted and whether anyone
waits; none of them is needed for "stock returns at most once".

Invariant checked by the tests: `available + Σ qty(HELD) = seeded` for every item.

## 5. The races, as timelines

### 5a. Sweeper vs a late payment (`confirm`)

```
r1 HELD, expires 20:00:00
T1 20:00:01 Sweeper: SELECT ... FOR UPDATE SKIP LOCKED → r1, locks r1
T2 20:00:01 Checkout: UPDATE reservation SET status='CONFIRMED' WHERE id=r1 AND status='HELD' AND expires_at > now()
            → BLOCKS on the sweeper's row lock (it doesn't skip: SKIP LOCKED only applies to the sweeper's SELECT)
T3 20:00:02 Sweeper: release(r1, EXPIRED), COMMIT → r1 RELEASED/EXPIRED, available + qty
T4          Checkout wakes, re-checks the WHERE: status is RELEASED → 0 rows → confirm() returns Rejected(RELEASED)
            → ReservationConfirmRejected → order PAID → REFUNDING → CANCELLED (ADR 0003)
```

No oversell or undersell: the unit is back on sale; the customer is refunded. If the confirm had come first,
the sweeper's guarded release would have changed 0 rows. Even without the sweeper, `expires_at > now()` in the
confirm guard (DECISIONS #37) refuses an expired hold.

### 5b. Same user reserves again after expiry, before the sweep

```
alice: r1 HELD, expired, not swept yet
T1 alice reserves again: INSERT ... ON CONFLICT (user, store, product) WHERE status='HELD' DO NOTHING
   → conflict with r1 → no row
T2 SELECT id, expires_at <= now() AS expired ... → r1, expired = true
T3 release(r1, EXPIRED) inside this transaction → r1 RELEASED, its units back
T4 return null → the caller retries the claim in a new transaction → INSERT succeeds → stock decremented → 201
```

Before this, alice got r1 back (200) with a dead reservation, and the unique index blocked a new hold until
the sweep.

If the sweeper releases r1 at the same moment: one of the two guarded releases wins; the other returns
`false`. Either way r1 is RELEASED exactly once, the code returns null and the next attempt claims a new hold.

## 6. Failure modes

| What fails | What happens | Visible as |
|---|---|---|
| A release throws (no stock row: should be impossible) | The whole batch rolls back; the next run retries the same rows, so that batch stays stuck | Error log every 2 s |
| Inventory down for minutes | Nothing swept; lazy expiry still refuses expired holds; on restart the loop drains the backlog | Stock unavailable longer; `sweeper released N` log on restart |
| Two or more replicas | Each takes different rows (SKIP LOCKED); collisions are no-ops | — |
| `seed()` (eval only) races a sweep of the same item | `seed` locks stock then reservations, the sweep the opposite: Postgres may abort one with a deadlock error | One failed eval setup or one retried batch |

## 7. Configuration

| Property | Env | Default |
|---|---|---|
| `inventory.reservation.ttl` | `RESERVATION_TTL` | `PT5M` |
| `inventory.sweeper.enabled` | `SWEEPER_ENABLED` | `true` |
| `inventory.sweeper.interval` | `SWEEPER_INTERVAL` | `PT2S` |
| `inventory.sweeper.batch-size` | `SWEEPER_BATCH` | `100` |

## 8. Tests (`ReservationSweeperTest`, scheduled sweep off, exact counts)

1. Expired holds → RELEASED/EXPIRED with stock back; a live hold untouched; a second sweep returns nothing.
2. A backlog of 157 holds with batch size 50 is drained by one `sweepOnce()` (4 batches, the last short).
3. **4 sweepers at once over 240 holds on 2 interleaved items**: total released = 240, no HELD left, each
   item back to exactly its seed, no deadlock. Mutation check: without the sort it deadlocks 3/3.
4. Expired, unswept hold + same user reserves → a new hold (`existing = false`), old one RELEASED/EXPIRED,
   stock = seed − new qty; the sweeper then finds nothing. Mutation check: without the branch it fails.

## 9. Still open

- ~~`confirm()` with `expires_at > now()` in its guard~~: done 12-23 (DECISIONS #37, #41-#43, `ReservationConfirmTest` 7/7;
  mutation checks: without the expiry condition the expired-unswept test fails; without `status = 'HELD'` 4 tests fail,
  2 of them on the table CHECK `reason_iff_released`, the database backstop).
- Outbox event per release (`StockReleased`): Thu (ADR 0004).
- Metric `inventory_sweeper_released_total` and backlog gauge (count of expired HELD): Sat (observability).

## 10. Interview questions this answers

- Why `SKIP LOCKED` if the release is already guarded? (Efficiency, not correctness: §4.)
- What breaks if the SELECT and the releases are in different transactions? (The locks: §3.)
- How do you run the sweeper on N instances? (SKIP LOCKED + guard; vs advisory lock / ShedLock / partitioning.)
- Why can the sweeper run in parallel when the outbox relay can't? (Release order doesn't matter; event
  order per key does: ADR 0004.)
- What if the sweeper is down for 10 minutes? (Lazy expiry: §2, §6.)
- How would you make it faster with 100k expired holds? (Set-based release with a grouped stock update; bigger batches; shorter interval.)
