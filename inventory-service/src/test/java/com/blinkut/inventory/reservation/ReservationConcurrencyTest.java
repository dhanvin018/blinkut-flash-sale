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
 * The inventory guarantees from ADR 0002, as executable specification. Each test hammers one
 * (store, product) row from many threads released at the same instant by a start gate, against a
 * real Postgres (Testcontainers), and then checks the database, not just the return values.
 *
 * <p>Every test uses its own store id, so tests don't interfere with each other.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class ReservationConcurrencyTest {

    private static final int THREADS = 200;

    @Autowired ReservationService reservations;
    @Autowired StockAdmin stockAdmin;
    @Autowired JdbcClient jdbc;

    @Test
    @DisplayName("200 users, 5 units, 1 each: exactly 5 reserve, 195 sold out, available ends at 0")
    void zeroOversellOnAHotRow() throws Exception {
        String store = uniqueStore();
        stockAdmin.seed(store, "p1", 5);

        List<ReserveResult> results = runConcurrently(THREADS,
                i -> () -> reservations.reserve("user-" + i, store, "p1", 1));

        assertThat(results).filteredOn(ReserveResult.Reserved.class::isInstance).hasSize(5);
        assertThat(results).filteredOn(ReserveResult.SoldOut.class::isInstance).hasSize(THREADS - 5);
        assertThat(available(store, "p1")).isZero();
        assertThat(heldUnits(store, "p1")).isEqualTo(5);
    }

    @Test
    @DisplayName("qty > 1: 10 units, 50 users asking for 3 each → 3 succeed, 1 unit left, never negative")
    void multiUnitReservationsNeverOversell() throws Exception {
        String store = uniqueStore();
        stockAdmin.seed(store, "p1", 10);

        List<ReserveResult> results = runConcurrently(50,
                i -> () -> reservations.reserve("user-" + i, store, "p1", 3));

        assertThat(results).filteredOn(ReserveResult.Reserved.class::isInstance).hasSize(3);
        assertThat(available(store, "p1")).isEqualTo(1);
        assertThat(heldUnits(store, "p1")).isEqualTo(9);
    }

    @Test
    @DisplayName("stock + held units is conserved: available + HELD qty == seeded stock")
    void stockIsConserved() throws Exception {
        String store = uniqueStore();
        stockAdmin.seed(store, "p1", 37);

        runConcurrently(THREADS, i -> () -> reservations.reserve("user-" + i, store, "p1", 1 + i % 3));

        assertThat(available(store, "p1") + heldUnits(store, "p1")).isEqualTo(37);
        assertThat(available(store, "p1")).isGreaterThanOrEqualTo(0);
    }

    @Test
    @DisplayName("a retried reserve (same user, store, product) returns the same reservation and takes stock once")
    void retriedReserveIsIdempotent() throws Exception {
        String store = uniqueStore();
        stockAdmin.seed(store, "p1", 5);

        // The same user's request arrives 20 times at once (client retries after timeouts).
        List<ReserveResult> results = runConcurrently(20,
                i -> () -> reservations.reserve("same-user", store, "p1", 1));

        assertThat(results).allMatch(ReserveResult.Reserved.class::isInstance);
        assertThat(results).map(r -> ((ReserveResult.Reserved) r).reservationId()).containsOnly(
                ((ReserveResult.Reserved) results.getFirst()).reservationId());
        assertThat(available(store, "p1")).isEqualTo(4);
        assertThat(heldUnits(store, "p1")).isEqualTo(1);
    }

    @Test
    @DisplayName("releasing the same reservation from 50 threads returns its stock exactly once")
    void doubleReleaseNeverCreatesPhantomStock() throws Exception {
        String store = uniqueStore();
        stockAdmin.seed(store, "p1", 3);
        UUID id = ((ReserveResult.Reserved) reservations.reserve("user-1", store, "p1", 2)).reservationId();
        assertThat(available(store, "p1")).isEqualTo(1);

        // The sweeper, a payment-failed event and a user cancel all race to release it.
        List<Boolean> released = runConcurrently(50, i -> () -> reservations.release(id,
                ReleaseReason.values()[i % ReleaseReason.values().length]));

        assertThat(released).filteredOn(Boolean::booleanValue).hasSize(1);
        assertThat(available(store, "p1")).isEqualTo(3);
        assertThat(status(id)).isEqualTo("RELEASED");
    }

    @Test
    @DisplayName("after a release, the unit can be reserved again by someone else")
    void releasedStockIsReservable() {
        String store = uniqueStore();
        stockAdmin.seed(store, "p1", 1);
        UUID first = ((ReserveResult.Reserved) reservations.reserve("user-1", store, "p1", 1)).reservationId();
        assertThat(reservations.reserve("user-2", store, "p1", 1)).isInstanceOf(ReserveResult.SoldOut.class);

        assertThat(reservations.release(first, ReleaseReason.CANCELLED)).isTrue();

        assertThat(reservations.reserve("user-2", store, "p1", 1)).isInstanceOf(ReserveResult.Reserved.class);
        assertThat(available(store, "p1")).isZero();
    }

    // --- helpers -------------------------------------------------------------------------

    @FunctionalInterface
    interface TaskFactory<T> {
        Callable<T> task(int i);
    }

    /** Starts n tasks that all wait on one gate, opens the gate, and collects every result. */
    private static <T> List<T> runConcurrently(int n, TaskFactory<T> factory) throws Exception {
        CountDownLatch ready = new CountDownLatch(n);
        CountDownLatch go = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(n)) {
            List<Future<T>> futures = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                Callable<T> task = factory.task(i);
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await();
                    return task.call();
                }));
            }
            assertThat(ready.await(30, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            List<T> results = new ArrayList<>();
            for (Future<T> f : futures) {
                results.add(f.get(60, TimeUnit.SECONDS));
            }
            return results;
        }
    }

    private int available(String store, String product) {
        return jdbc.sql("SELECT available FROM stock WHERE store_id = :s AND product_id = :p")
                .param("s", store).param("p", product).query(Integer.class).single();
    }

    private int heldUnits(String store, String product) {
        return jdbc.sql("""
                SELECT COALESCE(SUM(qty), 0) FROM reservation
                WHERE store_id = :s AND product_id = :p AND status = 'HELD'
                """).param("s", store).param("p", product).query(Integer.class).single();
    }

    private String status(UUID id) {
        return jdbc.sql("SELECT status FROM reservation WHERE id = :id")
                .param("id", id).query(String.class).single();
    }

    private static String uniqueStore() {
        return "store-" + UUID.randomUUID();
    }
}
