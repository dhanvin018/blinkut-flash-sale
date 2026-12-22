package com.blinkut.checkout.order;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** SQL for {@code orders}. No status transitions here: those belong to the saga (ADR 0003, Dhanvin). */
@Repository
public class OrderRepository {

    private static final String COLUMNS =
            "id, user_id, reservation_id, store_id, product_id, qty, amount, status, payment_id, created_at";

    private final JdbcClient jdbc;

    public OrderRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Inserts a PAYMENT_PENDING order unless the reservation already has one (UNIQUE reservation_id).
     * ON CONFLICT, not catch-the-exception: a failed statement aborts the whole Postgres transaction.
     *
     * @return the new order, or empty if the reservation already had an order
     */
    public Optional<Order> insertIfAbsent(Order o) {
        return jdbc.sql("""
                INSERT INTO orders (id, user_id, reservation_id, store_id, product_id, qty, amount, status)
                VALUES (:id, :user, :reservation, :store, :product, :qty, :amount, 'PAYMENT_PENDING')
                ON CONFLICT (reservation_id) DO NOTHING
                RETURNING %s
                """.formatted(COLUMNS))
                .param("id", o.id())
                .param("user", o.userId())
                .param("reservation", o.reservationId())
                .param("store", o.storeId())
                .param("product", o.productId())
                .param("qty", o.qty())
                .param("amount", o.amount())
                .query(OrderRepository::map)
                .optional();
    }

    public Optional<Order> findById(UUID id) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM orders WHERE id = :id")
                .param("id", id).query(OrderRepository::map).optional();
    }

    /** Object-level authorization (CLAUDE.md §4): by id AND owner, so another user's order is a 404. */
    public Optional<Order> findByIdAndUser(UUID id, String userId) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM orders WHERE id = :id AND user_id = :user")
                .param("id", id).param("user", userId).query(OrderRepository::map).optional();
    }

    public Optional<Order> findByReservation(UUID reservationId) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM orders WHERE reservation_id = :r")
                .param("r", reservationId).query(OrderRepository::map).optional();
    }

    /** Records the provider's payment id once (guarded: never overwrites one already set). */
    public boolean setPaymentId(UUID orderId, String paymentId) {
        return jdbc.sql("UPDATE orders SET payment_id = :p, updated_at = now() WHERE id = :id AND payment_id IS NULL")
                .param("p", paymentId).param("id", orderId).update() == 1;
    }

    private static Order map(ResultSet rs, int n) throws SQLException {
        return new Order(
                rs.getObject("id", UUID.class),
                rs.getString("user_id"),
                rs.getObject("reservation_id", UUID.class),
                rs.getString("store_id"),
                rs.getString("product_id"),
                rs.getInt("qty"),
                rs.getLong("amount"),
                OrderStatus.valueOf(rs.getString("status")),
                rs.getString("payment_id"),
                rs.getTimestamp("created_at").toInstant());
    }
}
