package com.blinkut.inventory.reservation;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/**
 * {@code GET /internal/reservations/{id}}: the read-only "is this reservation HELD, and whose is it?"
 * check that checkout makes before creating an order (ADR 0003, the one synchronous call it keeps).
 * Internal network only; the gateway doesn't route {@code /internal/**}. Changes nothing.
 *
 * <p>{@code live} applies lazy expiry the same way as every other reader: HELD and not past
 * {@code expires_at} (DECISIONS #36, #37).
 */
@RestController
public class ReservationQueryController {

    private final JdbcClient jdbc;

    public ReservationQueryController(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @GetMapping("/internal/reservations/{id}")
    public ResponseEntity<Map<String, Object>> get(@PathVariable UUID id) {
        return ResponseEntity.of(jdbc.sql("""
                SELECT id, user_id, store_id, product_id, qty, status, expires_at,
                       (status = 'HELD' AND expires_at > now()) AS live
                  FROM reservation WHERE id = :id
                """)
                .param("id", id)
                .query((rs, n) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("reservation_id", rs.getObject("id", UUID.class));
                    m.put("user_id", rs.getString("user_id"));
                    m.put("store_id", rs.getString("store_id"));
                    m.put("product_id", rs.getString("product_id"));
                    m.put("qty", rs.getInt("qty"));
                    m.put("status", rs.getString("status"));
                    m.put("expires_at", rs.getTimestamp("expires_at").toInstant().toString());
                    m.put("live", rs.getBoolean("live"));
                    return m;
                })
                .optional());
    }
}
