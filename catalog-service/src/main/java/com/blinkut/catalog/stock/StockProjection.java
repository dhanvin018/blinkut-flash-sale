package com.blinkut.catalog.stock;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * The catalog's copy of stock (read model). One rule makes it safe against repeats and reordering:
 * a change is applied only if its version is newer than the stored one (DECISIONS #90).
 */
@Repository
public class StockProjection {

    public record ProductStock(String productId, int available, long version, Instant updatedAt) {}

    private final JdbcClient jdbc;

    public StockProjection(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** @return true if the row changed (the event was newer), false if it was old or a repeat */
    public boolean apply(String storeId, String productId, int available, long version, Instant occurredAt) {
        // One statement: insert, or update only when newer. Concurrent applies of the same row are
        // serialised by the row lock, and the WHERE is re-checked after the wait, so the newest wins.
        return jdbc.sql("""
                INSERT INTO product_stock (store_id, product_id, available, version, event_at)
                VALUES (:store, :product, :available, :version, :at)
                ON CONFLICT (store_id, product_id) DO UPDATE
                   SET available = EXCLUDED.available, version = EXCLUDED.version,
                       event_at = EXCLUDED.event_at, updated_at = now()
                 WHERE product_stock.version < EXCLUDED.version
                """)
                .param("store", storeId)
                .param("product", productId)
                .param("available", available)
                .param("version", version)
                .param("at", OffsetDateTime.ofInstant(occurredAt, ZoneOffset.UTC))
                .update() == 1;
    }

    public List<ProductStock> byStore(String storeId) {
        return jdbc.sql("""
                SELECT product_id, available, version, event_at FROM product_stock
                 WHERE store_id = :store ORDER BY product_id LIMIT 500
                """)
                .param("store", storeId)
                .query((rs, n) -> new ProductStock(rs.getString("product_id"), rs.getInt("available"),
                        rs.getLong("version"), rs.getObject("event_at", OffsetDateTime.class).toInstant()))
                .list();
    }
}
