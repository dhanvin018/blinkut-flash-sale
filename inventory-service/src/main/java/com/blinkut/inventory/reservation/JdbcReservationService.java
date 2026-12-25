package com.blinkut.inventory.reservation;

import com.blinkut.inventory.admission.SoldOutFlags;
import com.blinkut.inventory.outbox.Outbox;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Guarded reserve and release (ADR 0002 §2, §5, §7). Spec: {@code ReservationConcurrencyTest}.
 *
 * <p>{@code reserve}: steps designed by Dhanvin (claim-then-act), code written by Claude at his
 * request on 2026-12-22. {@code release}: steps designed by Dhanvin (guarded transition, idempotent
 * no-op), code written by Claude at his request.
 *
 * <p>Transactions are programmatic ({@link TransactionTemplate}) rather than {@code @Transactional}:
 * the sold-out path returns a value instead of throwing, so it has to mark the transaction
 * rollback-only explicitly, and that is easiest to see and test when the boundary is in the code.
 */
@Service
public class JdbcReservationService implements ReservationService {

    /** See {@link #tryReserve}: a retry is needed only in a rare interleaving, never more than once in practice. */
    private static final int MAX_CLAIM_ATTEMPTS = 3;

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final Duration ttl;
    private final Outbox outbox;
    private final SoldOutFlags soldOut;

    public JdbcReservationService(JdbcClient jdbc, PlatformTransactionManager txManager,
            @Value("${inventory.reservation.ttl:PT5M}") Duration ttl, Outbox outbox, SoldOutFlags soldOut) {
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(txManager);
        this.ttl = ttl;
        this.outbox = outbox;
        this.soldOut = soldOut;
    }

    @Override
    public Optional<UUID> liveHold(String userId, String storeId, String productId) {
        return jdbc.sql("""
                SELECT id FROM reservation
                 WHERE user_id = :user AND store_id = :store AND product_id = :product
                   AND status = 'HELD' AND expires_at > now()
                """)
                .param("user", userId).param("store", storeId).param("product", productId)
                .query(UUID.class)
                .optional();
    }

    /**
     * Stock events for the catalog read model (ADR 0004, DECISIONS #89). Written in the same transaction
     * as the stock change (outbox: no dual write), while this transaction still holds the stock row's
     * lock, so for one (store, product) the outbox ids are in commit order. Key {@code store:product}:
     * same partition, same order. {@code version} lets the catalog ignore old or repeated events.
     */
    static void appendStockEvent(Outbox outbox, String type, String storeId, String productId,
            StockRow row, Map<String, Object> extra) {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("store_id", storeId);
        fields.put("product_id", productId);
        fields.put("available", row.available());
        fields.put("version", row.version());
        fields.putAll(extra);
        outbox.append(Outbox.INVENTORY_EVENTS, storeId + ":" + productId, type, fields);
    }

    @Override
    public ReserveResult reserve(String userId, String storeId, String productId, int qty) {
        return reserve(userId, storeId, productId, qty, false);
    }

    @Override
    public ReserveResult reserveForNearest(String userId, String storeId, String productId, int qty) {
        return reserve(userId, storeId, productId, qty, true);
    }

    private ReserveResult reserve(String userId, String storeId, String productId, int qty, boolean nearest) {
        if (qty <= 0) {
            throw new IllegalArgumentException("qty must be positive, was " + qty);
        }
        for (int attempt = 1; attempt <= MAX_CLAIM_ATTEMPTS; attempt++) {
            ReserveResult result = tx.execute(status -> tryReserve(status, userId, storeId, productId, qty, nearest));
            if (result != null) {
                return result;
            }
        }
        throw new IllegalStateException("could not claim or find a hold for user " + userId
                + " on " + storeId + "/" + productId + " after " + MAX_CLAIM_ATTEMPTS + " attempts");
    }

    /**
     * One attempt, in one transaction. Claim-then-act: take the (user, store, product) HELD key first,
     * touch the hot stock row only if we own the claim.
     *
     * @return the result, or null if the claim conflicted but the conflicting hold was gone by the time
     *     we read it (released or confirmed in between); the caller then tries again
     */
    private ReserveResult tryReserve(TransactionStatus status, String userId, String storeId,
            String productId, int qty, boolean nearest) {

        // 1. Claim. If another transaction holds an uncommitted claim on the same key, this waits for it:
        //    it committed → conflict, DO NOTHING, no row; it rolled back (e.g. sold out) → our insert goes in.
        //    No conflict target: a nearest claim must yield to either unique index, the per-store one or
        //    "one nearest hold per user and product" (ADR 0006 §4).
        //    ON CONFLICT, not catch-the-exception: a failed statement aborts the whole Postgres transaction.
        Optional<UUID> claimed = jdbc.sql("""
                INSERT INTO reservation (id, user_id, store_id, product_id, qty, status, expires_at, nearest)
                VALUES (:id, :user, :store, :product, :qty, 'HELD', now() + make_interval(secs => :ttl), :nearest)
                ON CONFLICT DO NOTHING
                RETURNING id
                """)
                .param("id", UUID.randomUUID())
                .param("user", userId)
                .param("store", storeId)
                .param("product", productId)
                .param("qty", qty)
                .param("ttl", ttl.toMillis() / 1000.0)
                .param("nearest", nearest)
                .query(UUID.class)
                .optional();

        if (claimed.isEmpty()) {
            // 2. A retry: hand back the existing hold, stock untouched. A new statement sees the latest
            //    committed rows (READ COMMITTED), so it sees the hold that caused the conflict, unless it
            //    was released or confirmed in the meantime → null → caller retries the claim.
            Optional<ExistingHold> existing = jdbc.sql("""
                    SELECT id, expires_at <= now() AS expired FROM reservation
                     WHERE user_id = :user AND product_id = :product AND status = 'HELD'
                       AND (store_id = :store OR (:nearest AND nearest))
                     ORDER BY nearest DESC LIMIT 1
                    """)
                    .param("nearest", nearest)
                    .param("user", userId)
                    .param("store", storeId)
                    .param("product", productId)
                    .query((rs, n) -> new ExistingHold(rs.getObject("id", UUID.class), rs.getBoolean("expired")))
                    .optional();
            if (existing.isEmpty()) {
                return null;
            }
            if (existing.get().expired()) {
                // Lazy expiry (design by Dhanvin, 2026-12-22): the hold is past its TTL but the sweeper
                // hasn't run yet. Handing it back would give the user a dead reservation (200), and the
                // unique index would block a new one until the sweep. Release it here (guarded, joins
                // this transaction, returns its stock) and let the caller claim again.
                release(existing.get().id(), ReleaseReason.EXPIRED);
                return null;
            }
            return new ReserveResult.Reserved(existing.get().id(), true);
        }

        // 3. We own the claim: guarded decrement. Waiters on the row lock re-check the WHERE against the
        //    latest committed row, so the last unit can be taken once.
        Optional<StockRow> updated = jdbc.sql("""
                UPDATE stock
                   SET available = available - :qty, version = version + 1, updated_at = now()
                 WHERE store_id = :store AND product_id = :product AND available >= :qty
                RETURNING available, version
                """)
                .param("qty", qty)
                .param("store", storeId)
                .param("product", productId)
                .query(StockRow.MAPPER)
                .optional();

        if (updated.isEmpty()) {
            // 4. Sold out (or no such product). We return instead of throwing, so the template would
            //    COMMIT the claim row: mark the transaction rollback-only to undo it.
            status.setRollbackOnly();
            return new ReserveResult.SoldOut();
        }

        appendStockEvent(outbox, "StockReserved", storeId, productId, updated.get(),
                Map.of("reservation_id", claimed.get(), "qty", qty));
        return new ReserveResult.Reserved(claimed.get(), false);
    }

    @Override
    public boolean release(UUID reservationId, ReleaseReason reason) {
        Boolean released = tx.execute(status -> {
            // 1. The transition rule lives in the WHERE: only HELD -> RELEASED. Of N concurrent releases,
            //    the first takes the row lock and wins; the others re-check status after the lock, see
            //    RELEASED (or CONFIRMED), change 0 rows. RETURNING gives qty/store/product from the row we
            //    actually changed, so there is no SELECT-then-UPDATE gap.
            Optional<HeldItem> item = jdbc.sql("""
                    UPDATE reservation
                       SET status = 'RELEASED', release_reason = :reason, updated_at = now()
                     WHERE id = :id AND status = 'HELD'
                    RETURNING qty, store_id, product_id
                    """)
                    .param("reason", reason.name())
                    .param("id", reservationId)
                    .query((rs, n) -> new HeldItem(rs.getInt("qty"), rs.getString("store_id"),
                            rs.getString("product_id")))
                    .optional();

            if (item.isEmpty()) {
                // 2. Already released or confirmed, or no such id: an idempotent no-op, not an error.
                return false;
            }

            // 3. Give the units back, in the same transaction, so stock returns exactly once (no phantom
            //    stock). Same lock order as reserve (reservation, then stock): no deadlock between them.
            HeldItem held = item.get();
            Optional<StockRow> restocked = jdbc.sql("""
                    UPDATE stock
                       SET available = available + :qty, version = version + 1, updated_at = now()
                     WHERE store_id = :store AND product_id = :product
                    RETURNING available, version
                    """)
                    .param("qty", held.qty())
                    .param("store", held.storeId())
                    .param("product", held.productId())
                    .query(StockRow.MAPPER)
                    .optional();

            if (restocked.isEmpty()) {
                // Should be impossible (a reservation only exists after its stock row was decremented).
                // Throwing rolls back step 1 too, so we never mark RELEASED without returning the units.
                throw new IllegalStateException("no stock row for " + held.storeId() + "/"
                        + held.productId() + " while releasing reservation " + reservationId);
            }

            // Stock is back: drop the sold-out hint once this commits (ADR 0005 §3).
            soldOut.clearAfterCommit(held.storeId(), held.productId());
            appendStockEvent(outbox, "StockReleased", held.storeId(), held.productId(), restocked.get(),
                    Map.of("reservation_id", reservationId, "qty", held.qty(), "reason", reason.name()));
            return true;
        });
        return Boolean.TRUE.equals(released);
    }

    /**
     * Guarded HELD → CONFIRMED. Design: Dhanvin and Claude (drill review 2026-12-23); code by Claude in
     * build mode. Spec: {@code ReservationConfirmTest}.
     */
    @Override
    public ConfirmResult confirm(UUID reservationId) {
        return tx.execute(status -> {
            // 1. The rule lives in the WHERE, as in release(): only a live hold can be confirmed.
            //    status = 'HELD': a concurrent release/sweep/confirm that locked the row first wins; this
            //    UPDATE waits for its lock, re-checks the WHERE on the committed row (EvalPlanQual), 0 rows.
            //    expires_at > now(): an expired hold is dead even if the sweeper hasn't run (DECISIONS #37);
            //    confirming it would sell a unit the sweeper is about to put back on sale.
            int updated = jdbc.sql("""
                    UPDATE reservation
                       SET status = 'CONFIRMED', updated_at = now()
                     WHERE id = :id AND status = 'HELD' AND expires_at > now()
                    """)
                    .param("id", reservationId)
                    .update();
            if (updated == 1) {
                // ReservationConfirmed / ReservationConfirmRejected are written by the caller,
                // saga.OrderEventsConsumer, in this same transaction (it joins it).
                return new ConfirmResult.Confirmed(reservationId);
            }

            // 2. 0 rows: the guard has already decided, this read only explains why. No lock needed: a
            //    row that isn't a live HELD can never become one again (CONFIRMED and RELEASED are terminal,
            //    and now() is fixed for the whole transaction, so "expired" can't flip back either).
            Optional<String> current = jdbc.sql("SELECT status FROM reservation WHERE id = :id")
                    .param("id", reservationId)
                    .query(String.class)
                    .optional();
            if (current.isEmpty()) {
                return new ConfirmResult.NotFound(reservationId);
            }
            return switch (current.get()) {
                case "CONFIRMED" -> new ConfirmResult.AlreadyConfirmed(reservationId);
                case "RELEASED" -> new ConfirmResult.Rejected(reservationId, ConfirmResult.Why.RELEASED);
                // Still HELD after a 0-row guarded update → past expires_at (the only other condition).
                // Not released here: the sweeper returns the stock within one interval (ADR 0002 §5).
                default -> new ConfirmResult.Rejected(reservationId, ConfirmResult.Why.EXPIRED);
            };
        });
    }

    /** A stock row after a change: what the catalog read model needs. */
    record StockRow(int available, long version) {
        static final org.springframework.jdbc.core.RowMapper<StockRow> MAPPER =
                (rs, n) -> new StockRow(rs.getInt("available"), rs.getLong("version"));
    }

    /** A HELD reservation found on the conflict path, and whether its TTL has passed. */
    private record ExistingHold(UUID id, boolean expired) {}

    /** The fields of a released reservation needed to give its stock back. */
    private record HeldItem(int qty, String storeId, String productId) {}
}
