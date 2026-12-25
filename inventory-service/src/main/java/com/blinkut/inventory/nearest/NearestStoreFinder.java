package com.blinkut.inventory.nearest;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * Reads for the nearest-store search (ADR 0006 §2). Plain reads: they suggest where to try, and may be
 * stale; only the guarded reserve decides.
 */
@Repository
class NearestStoreFinder {

    /** Great-circle (haversine) distance in km. least(1, ...) guards asin against rounding above 1. */
    private static final String DISTANCE_KM = """
            2 * 6371 * asin(sqrt(least(1.0,
                power(sin(radians(l.lat - :lat) / 2), 2)
                + cos(radians(:lat)) * cos(radians(l.lat)) * power(sin(radians(l.lng - :lng) / 2), 2))))
            """;

    record Candidate(String storeId, double distanceKm) {}

    /** {@code distanceKm} is null if the store has no location (a hold made directly at that store). */
    record Hold(UUID reservationId, String storeId, Double distanceKm) {}

    private final JdbcClient jdbc;
    private final double maxRadiusKm;
    private final int limit;

    NearestStoreFinder(JdbcClient jdbc,
            @Value("${inventory.nearest.max-radius-km:10}") double maxRadiusKm,
            @Value("${inventory.nearest.candidates:5}") int limit) {
        this.jdbc = jdbc;
        this.maxRadiusKm = maxRadiusKm;
        this.limit = limit;
    }

    /** Stores in range that had enough stock at this moment, nearest first. */
    List<Candidate> candidates(String productId, int qty, double lat, double lng) {
        return jdbc.sql("""
                SELECT store_id, km FROM (
                    SELECT s.store_id, %s AS km
                      FROM stock s JOIN store_location l ON l.store_id = s.store_id
                     WHERE s.product_id = :product AND s.available >= :qty
                ) c
                 WHERE km <= :radius
                 ORDER BY km, store_id
                 LIMIT :limit
                """.formatted(DISTANCE_KM))
                .param("product", productId).param("qty", qty)
                .param("lat", lat).param("lng", lng)
                .param("radius", maxRadiusKm).param("limit", limit)
                .query((rs, n) -> new Candidate(rs.getString("store_id"), rs.getDouble("km")))
                .list();
    }

    /** The user's live hold from an earlier nearest search for this product, if any. */
    Optional<Hold> liveNearestHold(String userId, String productId, double lat, double lng) {
        return jdbc.sql("""
                SELECT r.id, r.store_id, %s AS km
                  FROM reservation r LEFT JOIN store_location l ON l.store_id = r.store_id
                 WHERE r.user_id = :user AND r.product_id = :product AND r.nearest
                   AND r.status = 'HELD' AND r.expires_at > now()
                """.formatted(DISTANCE_KM))
                .param("user", userId).param("product", productId)
                .param("lat", lat).param("lng", lng)
                .query((rs, n) -> hold(rs))
                .optional();
    }

    Hold byId(UUID reservationId, double lat, double lng) {
        return jdbc.sql("""
                SELECT r.id, r.store_id, %s AS km
                  FROM reservation r LEFT JOIN store_location l ON l.store_id = r.store_id
                 WHERE r.id = :id
                """.formatted(DISTANCE_KM))
                .param("id", reservationId).param("lat", lat).param("lng", lng)
                .query((rs, n) -> hold(rs))
                .single();
    }

    private static Hold hold(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new Hold(rs.getObject("id", UUID.class), rs.getString("store_id"),
                rs.getObject("km", Double.class));
    }
}
