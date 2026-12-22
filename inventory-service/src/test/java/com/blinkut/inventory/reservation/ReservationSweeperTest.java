package com.blinkut.inventory.reservation;

import static org.assertj.core.api.Assertions.assertThat;

import com.blinkut.inventory.TestcontainersConfiguration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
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
 * TTL sweeper and lazy expiry (ADR 0002 §5). The scheduled sweep is off here so each test can count
 * exactly what sweepOnce() released (each test context has its own Postgres container, so the counts
 * are exact); holds are made "expired" by moving their timestamps back.
 */
@SpringBootTest(properties = {"inventory.sweeper.enabled=false", "inventory.sweeper.batch-size=50"})
@Import(TestcontainersConfiguration.class)
class ReservationSweeperTest {

    @Autowired ReservationService reservations;
    @Autowired ReservationSweeper sweeper;
    @Autowired StockAdmin stockAdmin;
    @Autowired JdbcClient jdbc;

    @Test
    @DisplayName("expired holds are released with reason EXPIRED and their stock comes back; live holds stay")
    void releasesOnlyExpiredHolds() {
        String store = uniqueStore();
        stockAdmin.seed(store, "p1", 10);
        UUID a = reserve("a", store, "p1", 2);
        UUID b = reserve("b", store, "p1", 3);
        UUID live = reserve("c", store, "p1", 1);
        expire(a);
        expire(b);

        assertThat(sweeper.sweepOnce()).isEqualTo(2);

        assertThat(statusAndReason(a)).isEqualTo("RELEASED/EXPIRED");
        assertThat(statusAndReason(b)).isEqualTo("RELEASED/EXPIRED");
        assertThat(statusAndReason(live)).isEqualTo("HELD/null");
        assertThat(available(store, "p1")).isEqualTo(10 - 1);
        assertThat(sweeper.sweepOnce()).as("nothing left to sweep").isZero();
        assertThat(available(store, "p1")).as("a second sweep gives nothing back again").isEqualTo(9);
    }

    @Test
    @DisplayName("a backlog bigger than one batch is drained by one sweepOnce call")
    void drainsABacklogInBatches() {
        String store = uniqueStore();
        int holds = 50 * 3 + 7; // batch size 50 → 4 batches, the last one short
        stockAdmin.seed(store, "p1", holds);
        for (int i = 0; i < holds; i++) {
            expire(reserve("u" + i, store, "p1", 1));
        }

        assertThat(sweeper.sweepOnce()).isEqualTo(holds);
        assertThat(available(store, "p1")).isEqualTo(holds);
        assertThat(heldCount(store)).isZero();
    }

    @Test
    @DisplayName("4 sweepers at once over 2 items: every hold released exactly once, no deadlock, no phantom stock")
    void concurrentSweepersReleaseEachHoldOnce() throws Exception {
        String store = uniqueStore();
        int perItem = 120;
        stockAdmin.seed(store, "p1", perItem);
        stockAdmin.seed(store, "p2", perItem);
        // Interleave the items by expiry, so every batch touches both stock rows in expiry order:
        // without the per-batch lock ordering, two sweepers would lock p1,p2 and p2,p1.
        for (int i = 0; i < perItem; i++) {
            expire(reserve("u" + i, store, i % 2 == 0 ? "p1" : "p2", 1), i * 2);
            expire(reserve("v" + i, store, i % 2 == 0 ? "p2" : "p1", 1), i * 2 + 1);
        }

        int sweepers = 4;
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Integer>> runs = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(sweepers)) {
            for (int i = 0; i < sweepers; i++) {
                runs.add(pool.submit(() -> {
                    go.await();
                    return sweeper.sweepOnce();
                }));
            }
            go.countDown();
            int total = 0;
            for (Future<Integer> run : runs) {
                total += run.get(60, TimeUnit.SECONDS); // a deadlock would surface here as an exception
            }
            assertThat(total).as("releases across all sweepers").isEqualTo(2 * perItem);
        }

        assertThat(heldCount(store)).isZero();
        assertThat(available(store, "p1")).as("p1 back to exactly its seed").isEqualTo(perItem);
        assertThat(available(store, "p2")).as("p2 back to exactly its seed").isEqualTo(perItem);
    }

    @Test
    @DisplayName("same user reserves again after their hold expired but before a sweep: a new hold, not the dead one")
    void reserveReplacesAnExpiredUnsweptHold() {
        String store = uniqueStore();
        stockAdmin.seed(store, "p1", 5);
        UUID old = reserve("alice", store, "p1", 2);
        expire(old);

        ReserveResult again = reservations.reserve("alice", store, "p1", 2);

        assertThat(again).isInstanceOf(ReserveResult.Reserved.class);
        ReserveResult.Reserved fresh = (ReserveResult.Reserved) again;
        assertThat(fresh.existing()).as("a new hold, not the expired one handed back").isFalse();
        assertThat(fresh.reservationId()).isNotEqualTo(old);
        assertThat(statusAndReason(old)).isEqualTo("RELEASED/EXPIRED");
        assertThat(available(store, "p1")).as("old units back, new units taken").isEqualTo(5 - 2);
        assertThat(sweeper.sweepOnce()).as("already released inline, nothing left to sweep").isZero();
        assertThat(available(store, "p1")).isEqualTo(3);
    }

    // --- helpers -------------------------------------------------------------------------

    private UUID reserve(String user, String store, String product, int qty) {
        return ((ReserveResult.Reserved) reservations.reserve(user, store, product, qty)).reservationId();
    }

    /** Moves a hold's TTL into the past (keeping expires_at > created_at, a table CHECK). */
    private void expire(UUID id) {
        expire(id, 0);
    }

    /** As {@link #expire(UUID)}; a larger {@code order} expires later, to control the sweep order. */
    private void expire(UUID id, int order) {
        jdbc.sql("""
                UPDATE reservation
                   SET created_at = now() - interval '1 hour',
                       expires_at = now() - interval '30 minutes' + make_interval(secs => :order)
                 WHERE id = :id
                """).param("order", order).param("id", id).update();
    }

    private String statusAndReason(UUID id) {
        return jdbc.sql("SELECT status || '/' || COALESCE(release_reason, 'null') FROM reservation WHERE id = :id")
                .param("id", id).query(String.class).single();
    }

    private int available(String store, String product) {
        return jdbc.sql("SELECT available FROM stock WHERE store_id = :s AND product_id = :p")
                .param("s", store).param("p", product).query(Integer.class).single();
    }

    private int heldCount(String store) {
        return jdbc.sql("SELECT count(*) FROM reservation WHERE store_id = :s AND status = 'HELD'")
                .param("s", store).query(Integer.class).single();
    }

    private static String uniqueStore() {
        return "store-" + UUID.randomUUID();
    }
}
