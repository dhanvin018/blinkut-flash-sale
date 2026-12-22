package com.blinkut.inventory.reservation;

import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * TTL sweeper (ADR 0002 §5): gives the stock of expired HELD reservations back. Design by Dhanvin
 * (2026-12-22): bounded batches, SELECT and releases in ONE transaction so the row locks still mean
 * something, reuse {@link ReservationService#release}; code written by Claude in build mode.
 *
 * <p>The sweeper only reclaims stock; it is not what makes a hold expire. Readers check
 * {@code expires_at} themselves (lazy expiry: reserve's existing-hold path, and confirm() on Wed),
 * so how late the sweeper runs changes how long stock sits unavailable, never correctness.
 *
 * <p>Several instances can run this at once: {@code SKIP LOCKED} gives each one different rows, and
 * even if two got the same row, release() is guarded and the second call is a no-op.
 */
@Component
public class ReservationSweeper {

    private static final Logger log = LoggerFactory.getLogger(ReservationSweeper.class);

    private final JdbcClient jdbc;
    private final ReservationService reservations;
    private final TransactionTemplate tx;
    private final int batchSize;

    public ReservationSweeper(JdbcClient jdbc, ReservationService reservations,
            PlatformTransactionManager txManager,
            @Value("${inventory.sweeper.batch-size:100}") int batchSize) {
        this.jdbc = jdbc;
        this.reservations = reservations;
        this.tx = new TransactionTemplate(txManager);
        this.batchSize = batchSize;
    }

    @Scheduled(fixedDelayString = "${inventory.sweeper.interval:PT2S}")
    public void scheduledSweep() {
        int released = sweepOnce();
        if (released > 0) {
            log.info("sweeper released {} expired reservations", released);
        }
    }

    /**
     * Sweeps until the backlog is empty: one bounded batch per transaction, repeated while a batch
     * comes back full.
     *
     * @return how many reservations this call released
     */
    public int sweepOnce() {
        int total = 0;
        while (true) {
            Integer released = tx.execute(status -> sweepBatch());
            int n = released == null ? 0 : released;
            total += n;
            if (n < batchSize) {
                return total;
            }
        }
    }

    /** One batch, inside the caller's transaction. release() joins it (REQUIRED propagation). */
    private int sweepBatch() {
        // Oldest first; LIMIT bounds the locks and the transaction length; SKIP LOCKED lets another
        // sweeper take the next rows instead of queueing behind ours (and never waits on a row that
        // a confirm or release is changing right now). Uses the partial index reservation_held_by_expiry.
        List<Expired> batch = jdbc.sql("""
                SELECT id, store_id, product_id FROM reservation
                 WHERE status = 'HELD' AND expires_at < now()
                 ORDER BY expires_at
                 LIMIT :limit
                 FOR UPDATE SKIP LOCKED
                """)
                .param("limit", batchSize)
                .query((rs, n) -> new Expired(rs.getObject("id", UUID.class), rs.getString("store_id"),
                        rs.getString("product_id")))
                .list();

        // Consistent lock order: each release locks a stock row until COMMIT. Two sweepers releasing
        // items A,B and B,A would deadlock; sorted by item, every transaction takes stock locks in the
        // same order.
        int released = 0;
        for (Expired e : batch.stream().sorted(BY_ITEM).toList()) {
            if (reservations.release(e.id(), ReleaseReason.EXPIRED)) {
                released++;
            }
        }
        // Trade-off of one transaction per batch: if one release throws (no stock row: should be
        // impossible), the whole batch rolls back and is retried on the next run.
        return released;
    }

    private static final Comparator<Expired> BY_ITEM =
            Comparator.comparing(Expired::storeId).thenComparing(Expired::productId);

    private record Expired(UUID id, String storeId, String productId) {}
}
