package com.blinkut.inventory.reservation;

import java.time.Duration;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/**
 * DHANVIN WRITES THIS CLASS (pair mode, CLAUDE.md §3). Spec: ADR 0002 §2, §5, §7, and
 * {@code ReservationConcurrencyTest}, which must pass.
 *
 * <p>Hints, not code:
 * <ul>
 *   <li>Annotate the two public methods with {@code @Transactional}: the guarded UPDATE and the
 *       INSERT (or the release UPDATE and the stock UPDATE) must commit or roll back together.</li>
 *   <li>Use {@code jdbc.sql("...").param("name", value).update()}; it returns the number of rows changed.
 *       That number is your decision (1 = it happened, 0 = it didn't), never a separate SELECT first.</li>
 *   <li>Retry idempotency (§7): what happens to your INSERT when the partial unique index fires?
 *       Order the steps so a retry never takes stock it then has to give back. Hint: look for the
 *       existing HELD reservation first, and think about why that check alone isn't enough under concurrency.</li>
 *   <li>{@code ttl} is injected below; {@code expires_at = now() + ttl}.</li>
 *   <li>Outbox events come later (Thu); leave a {@code // TODO outbox} where they'll go.</li>
 * </ul>
 */
@Service
public class JdbcReservationService implements ReservationService {

    private final JdbcClient jdbc;
    private final Duration ttl;

    public JdbcReservationService(JdbcClient jdbc,
            @Value("${inventory.reservation.ttl:PT5M}") Duration ttl) {
        this.jdbc = jdbc;
        this.ttl = ttl;
    }

    @Override
    public ReserveResult reserve(String userId, String storeId, String productId, int qty) {
        throw new UnsupportedOperationException("TODO Dhanvin: guarded reserve, ADR 0002 §2 and §7");
    }

    @Override
    public boolean release(UUID reservationId, ReleaseReason reason) {
        throw new UnsupportedOperationException("TODO Dhanvin: guarded release, ADR 0002 §5");
    }
}
