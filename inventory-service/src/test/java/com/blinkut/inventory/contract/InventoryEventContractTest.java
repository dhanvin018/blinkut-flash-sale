package com.blinkut.inventory.contract;

import static org.assertj.core.api.Assertions.assertThat;

import com.blinkut.inventory.TestcontainersConfiguration;
import com.blinkut.inventory.reservation.ReleaseReason;
import com.blinkut.inventory.reservation.ReservationService;
import com.blinkut.inventory.reservation.ReserveResult;
import com.blinkut.inventory.reservation.StockAdmin;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Stock events (M4, DECISIONS #89) as specification: written in the same transaction as the stock
 * change, carrying the stock level after it, keyed by store:product, and matching docs/events.
 */
@SpringBootTest(properties = {"inventory.sweeper.enabled=false", "outbox.relay.enabled=false"})
@Import(TestcontainersConfiguration.class)
class InventoryEventContractTest {

    @Autowired ReservationService reservations;
    @Autowired StockAdmin stockAdmin;
    @Autowired JdbcClient jdbc;

    record Row(String type, String key, String payload) {}

    private List<Row> events(String store) {
        return jdbc.sql("""
                SELECT event_type, msg_key, payload::text AS p FROM outbox
                 WHERE payload->>'store_id' = :s ORDER BY id
                """).param("s", store)
                .query((rs, n) -> new Row(rs.getString("event_type"), rs.getString("msg_key"), rs.getString("p")))
                .list();
    }

    @Test
    @DisplayName("seed → reserve → sold out → release: StockSet, StockReserved, (nothing), StockReleased, in order")
    void stockChangesEmitOneEventEach() {
        String store = "s-" + UUID.randomUUID();
        stockAdmin.seed(store, "p1", 1);
        UUID r = ((ReserveResult.Reserved) reservations.reserve("alice", store, "p1", 1)).reservationId();
        assertThat(reservations.reserve("bob", store, "p1", 1)).isInstanceOf(ReserveResult.SoldOut.class);
        assertThat(reservations.reserve("alice", store, "p1", 1)).as("retry, stock untouched")
                .isInstanceOf(ReserveResult.Reserved.class);
        reservations.release(r, ReleaseReason.PAYMENT_FAILED);
        reservations.release(r, ReleaseReason.PAYMENT_FAILED); // repeat: no-op, no event

        List<Row> rows = events(store);
        assertThat(rows).extracting(Row::type).containsExactly("StockSet", "StockReserved", "StockReleased");
        assertThat(rows).extracting(Row::key).containsOnly(store + ":p1");
        assertThat(rows.get(0).payload()).contains("\"available\": 1");
        assertThat(rows.get(1).payload()).contains("\"available\": 0").contains(r.toString());
        assertThat(rows.get(2).payload()).contains("\"available\": 1").contains("PAYMENT_FAILED");
        for (Row row : rows) {
            assertThat(EventContract.problems(row.payload())).as(row.type()).isEmpty();
        }
    }

    @Test
    @DisplayName("versions only go up per item, so the read model can drop old or repeated events")
    void versionsAreIncreasing() {
        String store = "s-" + UUID.randomUUID();
        stockAdmin.seed(store, "p1", 5);
        for (int i = 0; i < 3; i++) reservations.reserve("u" + i, store, "p1", 1);
        stockAdmin.seed(store, "p1", 5);
        List<Long> versions = jdbc.sql("""
                SELECT (payload->>'version')::bigint FROM outbox WHERE payload->>'store_id' = :s ORDER BY id
                """).param("s", store).query(Long.class).list();
        assertThat(versions).hasSize(5).isSorted().doesNotHaveDuplicates();
    }

    @Test
    @DisplayName("reservation outcomes match their schemas too (consumer side reads the same files)")
    void everyOutboxEventMatchesItsSchema() {
        List<String> all = jdbc.sql("SELECT payload::text FROM outbox").query(String.class).list();
        assertThat(all).isNotEmpty();
        for (String p : all) {
            assertThat(EventContract.problems(p)).as(p).isEmpty();
        }
    }
}
