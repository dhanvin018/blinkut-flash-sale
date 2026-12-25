package com.blinkut.paymentmock.payment;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** The provider's payments in Postgres (O7, DECISIONS #119). Each method is one statement, so no transactions. */
@Repository
public class PaymentRepository {

    private final JdbcClient jdbc;

    public PaymentRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** @return false if the order already has a payment. Of two concurrent creates, one inserts and the other waits. */
    boolean insert(String paymentId, String orderId, long amount, Instant createdAt, Instant settleAt,
            String correlationId) {
        return jdbc.sql("""
                INSERT INTO payments (payment_id, order_id, amount, created_at, settle_at, correlation_id)
                VALUES (:id, :order, :amount, :created, :settle, :correlation)
                ON CONFLICT (order_id) DO NOTHING
                """)
                .param("id", paymentId).param("order", orderId).param("amount", amount)
                .param("created", utc(createdAt)).param("settle", utc(settleAt)).param("correlation", correlationId)
                .update() == 1;
    }

    /** Moves {@code from → to} only if the payment is in {@code from} now: cancel vs outcome has one winner. */
    boolean transition(String paymentId, PaymentStatus from, PaymentStatus to) {
        return jdbc.sql("UPDATE payments SET status = :to WHERE payment_id = :id AND status = :from")
                .param("to", to.name()).param("id", paymentId).param("from", from.name()).update() == 1;
    }

    Optional<Payment> byId(String paymentId) {
        return jdbc.sql("SELECT * FROM payments WHERE payment_id = :id").param("id", paymentId)
                .query(PaymentRepository::map).optional();
    }

    Optional<Payment> byOrder(String orderId) {
        return jdbc.sql("SELECT * FROM payments WHERE order_id = :id").param("id", orderId)
                .query(PaymentRepository::map).optional();
    }

    /** PENDING payments whose outcome is due, oldest first. Includes those that came due while we were down. */
    List<Payment> due(Instant now, int limit) {
        return jdbc.sql("""
                SELECT * FROM payments WHERE status = 'PENDING' AND settle_at <= :now
                 ORDER BY settle_at LIMIT :limit
                """)
                .param("now", utc(now)).param("limit", limit).query(PaymentRepository::map).list();
    }

    private static Payment map(ResultSet rs, int row) throws SQLException {
        return new Payment(rs.getString("payment_id"), rs.getString("order_id"), rs.getLong("amount"),
                PaymentStatus.valueOf(rs.getString("status")),
                rs.getObject("created_at", OffsetDateTime.class).toInstant(), rs.getString("correlation_id"));
    }

    private static OffsetDateTime utc(Instant i) {
        return i.atOffset(ZoneOffset.UTC);
    }
}
