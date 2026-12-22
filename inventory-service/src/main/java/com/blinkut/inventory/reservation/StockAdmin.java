package com.blinkut.inventory.reservation;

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

    public StockAdmin(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional
    public void seed(String storeId, String productId, int stock) {
        jdbc.sql("""
                INSERT INTO stock (store_id, product_id, available, version)
                VALUES (:store, :product, :stock, 0)
                ON CONFLICT (store_id, product_id)
                DO UPDATE SET available = EXCLUDED.available, version = stock.version + 1
                """)
                .param("store", storeId)
                .param("product", productId)
                .param("stock", stock)
                .update();
    }
}
