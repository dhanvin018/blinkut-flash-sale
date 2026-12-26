package com.blinkut.inventory.reservation;

import com.blinkut.inventory.admission.SoldOutFlags;
import com.blinkut.inventory.outbox.Outbox;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Seeds stock for the eval hook ({@code POST /api/eval/setup}) and tests. Not a customer path:
 * it overwrites {@code available}, so it must never run while reservations are being taken for the
 * same row. Customer stock changes go only through {@link ReservationService}.
 */
@Component
public class StockAdmin {

    private final JdbcClient jdbc;
    private final Outbox outbox;
    private final SoldOutFlags soldOut;

    public StockAdmin(JdbcClient jdbc, Outbox outbox, SoldOutFlags soldOut) {
        this.jdbc = jdbc;
        this.outbox = outbox;
        this.soldOut = soldOut;
    }

    /**
     * Sets the stock of one (store, product) to exactly {@code stock}. Any holds left from an earlier
     * run on the same item are cancelled WITHOUT returning their units: otherwise they would expire
     * later and add stock on top of the new seed (more units than seeded = an oversell by the
     * evaluators' count).
     *
     * <p>Order matters: stock first, then holds. Every reserve goes through the stock row's lock, so
     * once we own it, any earlier reserve has committed and its hold is visible to the second
     * statement (READ COMMITTED: a new snapshot per statement). The other way round, a hold that is
     * still uncommitted is missed, survives the re-seed, and adds its units back when it expires.
     *
     * <p>Trade-off: release() locks reservation then stock, so a release of the same item at the same
     * moment can deadlock with this; Postgres aborts one of the two and nothing is half-applied.
     */
    @Transactional
    public void seed(String storeId, String productId, int stock) {
        JdbcReservationService.StockRow row = jdbc.sql("""
                INSERT INTO stock (store_id, product_id, available, version)
                VALUES (:store, :product, :stock, 0)
                ON CONFLICT (store_id, product_id)
                DO UPDATE SET available = EXCLUDED.available, version = stock.version + 1
                RETURNING available, version
                """)
                .param("store", storeId)
                .param("product", productId)
                .param("stock", stock)
                .query(JdbcReservationService.StockRow.MAPPER)
                .single();
        jdbc.sql("""
                UPDATE reservation
                   SET status = 'RELEASED', release_reason = 'CANCELLED', updated_at = now()
                 WHERE store_id = :store AND product_id = :product AND status = 'HELD'
                """)
                .param("store", storeId)
                .param("product", productId)
                .update();
        // StockSet carries the absolute level: the catalog learns the item exists, and a replay that
        // starts here needs no earlier events (DECISIONS #89).
        JdbcReservationService.appendStockEvent(outbox, "StockSet", storeId, productId, row, Map.of());
        soldOut.clearAfterCommit(storeId, productId);
    }
}
