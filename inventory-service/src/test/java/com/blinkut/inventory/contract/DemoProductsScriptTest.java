package com.blinkut.inventory.contract;

import static org.assertj.core.api.Assertions.assertThat;

import com.blinkut.inventory.TestcontainersConfiguration;
import com.blinkut.inventory.reservation.ReservationService;
import com.blinkut.inventory.reservation.ReserveResult;
import com.blinkut.inventory.reservation.StockAdmin;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Runs the real deploy/demo-products.sql. It writes the outbox by hand instead of through {@code Outbox},
 * so without this test a changed event format or column would break it silently.
 */
@SpringBootTest(properties = {"inventory.sweeper.enabled=false", "outbox.relay.enabled=false"})
@Import(TestcontainersConfiguration.class)
class DemoProductsScriptTest {

    @Autowired ReservationService reservations;
    @Autowired StockAdmin stockAdmin;
    @Autowired JdbcClient jdbc;
    @Autowired DataSource dataSource;

    private void runScript() throws Exception {
        String schema = jdbc.sql("SELECT current_schema()").query(String.class).single();
        String sql = Files.readString(Path.of("../deploy/demo-products.sql"))
                .replace("search_path = inventory;", "search_path = " + schema + ";");
        try (var connection = dataSource.getConnection(); var statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private int available(String store, String product) {
        return jdbc.sql("SELECT available FROM stock WHERE store_id = :s AND product_id = :p")
                .param("s", store).param("p", product).query(Integer.class).single();
    }

    @Test
    @DisplayName("run → reserve → run again: levels reset, the old hold is cancelled, every event valid and newer")
    void addsAndResetsDemoProducts() throws Exception {
        String other = "s-" + UUID.randomUUID();
        stockAdmin.seed(other, "milk-500ml", 7);

        runScript();
        assertThat(available("demo", "milk-500ml")).isEqualTo(120);
        assertThat(reservations.reserve("alice", "demo", "diya-set-12", 1)).isInstanceOf(ReserveResult.SoldOut.class);
        UUID hold = ((ReserveResult.Reserved) reservations.reserve("alice", "demo", "milk-500ml", 1)).reservationId();
        assertThat(available("demo", "milk-500ml")).isEqualTo(119);

        runScript();
        assertThat(available("demo", "milk-500ml")).isEqualTo(120);
        assertThat(jdbc.sql("SELECT status FROM reservation WHERE id = :id").param("id", hold)
                .query(String.class).single()).isEqualTo("RELEASED");
        assertThat(available(other, "milk-500ml")).as("other stores untouched").isEqualTo(7);

        List<String> events = jdbc.sql("""
                SELECT payload::text FROM outbox WHERE payload->>'correlation_id' = 'demo-products'
                """).query(String.class).list();
        assertThat(events).as("8 products x 3 stores x 2 runs").hasSize(48);
        for (String event : events) {
            assertThat(EventContract.problems(event)).as(event).isEmpty();
        }
        assertThat(jdbc.sql("""
                SELECT (payload->>'version')::bigint FROM outbox
                 WHERE msg_key = 'demo:milk-500ml' ORDER BY id
                """).query(Long.class).list()).as("seed, reserve, reset").containsExactly(0L, 1L, 2L);
        // The last event of every item must equal the stock row, or the catalog would show the wrong level.
        assertThat(jdbc.sql("""
                SELECT count(*) FROM stock s
                  JOIN LATERAL (SELECT payload FROM outbox o WHERE o.msg_key = s.store_id || ':' || s.product_id
                                 ORDER BY id DESC LIMIT 1) e ON true
                 WHERE s.store_id LIKE 'demo%'
                   AND (e.payload->>'available')::int = s.available AND (e.payload->>'version')::bigint = s.version
                """).query(Integer.class).single()).isEqualTo(24);
    }
}
