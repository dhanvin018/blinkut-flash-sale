package com.blinkut.inventory.reservation;

import static org.assertj.core.api.Assertions.assertThat;

import com.blinkut.inventory.TestcontainersConfiguration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * confirm() as specification (ADR 0002 §4, DECISIONS #37, #41). Scheduled sweep off, so a test
 * decides exactly when a sweep happens.
 */
@SpringBootTest(properties = "inventory.sweeper.enabled=false")
@Import(TestcontainersConfiguration.class)
class ReservationConfirmTest {

    @Autowired ReservationService reservations;
    @Autowired ReservationSweeper sweeper;
    @Autowired StockAdmin stockAdmin;
    @Autowired JdbcClient jdbc;

    @Test
    @DisplayName("live hold: Confirmed, stock untouched, and a later sweep never gives the unit back")
    void confirmsALiveHold() {
        String store = uniqueStore();
        stockAdmin.seed(store, "p1", 3);
        UUID r = reserve("alice", store, "p1", 2);

        assertThat(reservations.confirm(r)).isEqualTo(new ConfirmResult.Confirmed(r));

        assertThat(status(r)).isEqualTo("CONFIRMED");
        assertThat(available(store, "p1")).as("units left at reserve time, confirm doesn't move them").isEqualTo(1);
        pastExpiry(r);
        assertThat(sweeper.sweepOnce()).as("a CONFIRMED hold is never swept").isZero();
        assertThat(available(store, "p1")).isEqualTo(1);
    }

    @Test
    @DisplayName("duplicate confirm: AlreadyConfirmed, nothing changes")
    void duplicateConfirmIsANoOp() {
        String store = uniqueStore();
        stockAdmin.seed(store, "p1", 1);
        UUID r = reserve("alice", store, "p1", 1);
        reservations.confirm(r);

        assertThat(reservations.confirm(r)).isEqualTo(new ConfirmResult.AlreadyConfirmed(r));
        assertThat(status(r)).isEqualTo("CONFIRMED");
        assertThat(available(store, "p1")).isZero();
    }

    @Test
    @DisplayName("expired but not yet swept (the 10:05:03 drill): Rejected EXPIRED; the sweep then puts the unit back")
    void expiredUnsweptHoldIsRejected() {
        String store = uniqueStore();
        stockAdmin.seed(store, "p1", 1);
        UUID r = reserve("alice", store, "p1", 1);
        pastExpiry(r);

        assertThat(reservations.confirm(r))
                .isEqualTo(new ConfirmResult.Rejected(r, ConfirmResult.Why.EXPIRED));
        assertThat(status(r)).as("confirm refuses; it doesn't release").isEqualTo("HELD");
        assertThat(available(store, "p1")).isZero();

        assertThat(sweeper.sweepOnce()).isEqualTo(1);
        assertThat(status(r)).isEqualTo("RELEASED");
        assertThat(available(store, "p1")).as("back on sale; the late payment is refunded").isEqualTo(1);
    }

    @Test
    @DisplayName("released hold (payment failed): Rejected RELEASED, stock not taken again")
    void releasedHoldIsRejected() {
        String store = uniqueStore();
        stockAdmin.seed(store, "p1", 1);
        UUID r = reserve("alice", store, "p1", 1);
        reservations.release(r, ReleaseReason.PAYMENT_FAILED);

        assertThat(reservations.confirm(r))
                .isEqualTo(new ConfirmResult.Rejected(r, ConfirmResult.Why.RELEASED));
        assertThat(status(r)).isEqualTo("RELEASED");
        assertThat(available(store, "p1")).isEqualTo(1);
    }

    @Test
    @DisplayName("unknown id: NotFound")
    void unknownIdIsNotFound() {
        UUID nobody = UUID.randomUUID();
        assertThat(reservations.confirm(nobody)).isEqualTo(new ConfirmResult.NotFound(nobody));
    }

    @Test
    @DisplayName("50 concurrent confirms of one hold (duplicate webhooks): exactly 1 Confirmed, 49 AlreadyConfirmed")
    void concurrentDuplicateConfirmsConfirmOnce() throws Exception {
        String store = uniqueStore();
        stockAdmin.seed(store, "p1", 1);
        UUID r = reserve("alice", store, "p1", 1);

        List<ConfirmResult> results = runConcurrently(50, i -> () -> reservations.confirm(r));

        assertThat(results).filteredOn(ConfirmResult.Confirmed.class::isInstance).hasSize(1);
        assertThat(results).filteredOn(ConfirmResult.AlreadyConfirmed.class::isInstance).hasSize(49);
        assertThat(available(store, "p1")).isZero();
    }

    @Test
    @DisplayName("confirm races release on 100 holds: each hold ends exactly one way, stock matches the releases")
    void confirmRacingReleaseHasOneWinnerPerHold() throws Exception {
        String store = uniqueStore();
        int holds = 100;
        stockAdmin.seed(store, "p1", holds);
        List<UUID> ids = new ArrayList<>();
        for (int i = 0; i < holds; i++) {
            ids.add(reserve("u" + i, store, "p1", 1));
        }

        // Even tasks confirm hold i/2, odd tasks release it: a confirm and a release per hold, all at once.
        List<Object> results = runConcurrently(2 * holds, i -> i % 2 == 0
                ? () -> reservations.confirm(ids.get(i / 2))
                : () -> reservations.release(ids.get(i / 2), ReleaseReason.EXPIRED));

        int confirmed = 0;
        int released = 0;
        for (int h = 0; h < holds; h++) {
            boolean confirmWon = results.get(2 * h) instanceof ConfirmResult.Confirmed;
            boolean releaseWon = Boolean.TRUE.equals(results.get(2 * h + 1));
            assertThat(confirmWon ^ releaseWon).as("hold %d: exactly one of confirm/release wins", h).isTrue();
            if (releaseWon) {
                assertThat(results.get(2 * h))
                        .isEqualTo(new ConfirmResult.Rejected(ids.get(h), ConfirmResult.Why.RELEASED));
            }
            assertThat(status(ids.get(h))).isEqualTo(confirmWon ? "CONFIRMED" : "RELEASED");
            confirmed += confirmWon ? 1 : 0;
            released += releaseWon ? 1 : 0;
        }
        assertThat(confirmed + released).isEqualTo(holds);
        assertThat(available(store, "p1")).as("only released units come back").isEqualTo(released);
    }

    // --- helpers -------------------------------------------------------------------------

    private UUID reserve(String user, String store, String product, int qty) {
        return ((ReserveResult.Reserved) reservations.reserve(user, store, product, qty)).reservationId();
    }

    /** Moves a hold's TTL into the past (keeping expires_at > created_at, a table CHECK). */
    private void pastExpiry(UUID id) {
        jdbc.sql("""
                UPDATE reservation
                   SET created_at = now() - interval '1 hour', expires_at = now() - interval '3 seconds'
                 WHERE id = :id
                """).param("id", id).update();
    }

    private String status(UUID id) {
        return jdbc.sql("SELECT status FROM reservation WHERE id = :id").param("id", id).query(String.class).single();
    }

    private int available(String store, String product) {
        return jdbc.sql("SELECT available FROM stock WHERE store_id = :s AND product_id = :p")
                .param("s", store).param("p", product).query(Integer.class).single();
    }

    /** Runs n tasks released at the same instant by a start gate; results in task order. */
    @SuppressWarnings("unchecked")
    private <T> List<T> runConcurrently(int n, java.util.function.IntFunction<Callable<? extends T>> task)
            throws Exception {
        CountDownLatch go = new CountDownLatch(1);
        List<Future<T>> futures = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(Math.min(n, 64))) {
            for (int i = 0; i < n; i++) {
                Callable<? extends T> c = task.apply(i);
                futures.add(pool.submit(() -> {
                    go.await();
                    return (T) c.call();
                }));
            }
            go.countDown();
            List<T> results = new ArrayList<>();
            for (Future<T> f : futures) {
                results.add(f.get(60, TimeUnit.SECONDS));
            }
            return results;
        }
    }

    private static String uniqueStore() {
        return "store-" + UUID.randomUUID();
    }
}
