package com.blinkut.checkout.order;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** SQL for {@code orders}. Status changes only through {@link #transition} (guarded), called by the saga. */
@Repository
public class OrderRepository {

    private static final String COLUMNS =
            "id, user_id, reservation_id, store_id, product_id, qty, amount, status, payment_id, created_at, correlation_id";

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
                INSERT INTO orders (id, user_id, reservation_id, store_id, product_id, qty, amount, status,
                                    correlation_id)
                VALUES (:id, :user, :reservation, :store, :product, :qty, :amount, 'PAYMENT_PENDING', :correlation)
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
                .param("correlation", o.correlationId())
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

    /**
     * The saga's only way to change a status (ADR 0003 D3): a guarded transition. The rule is in the
     * WHERE, so of two racing callers (webhook vs reconciliation, a duplicate event) exactly one gets the
     * row back; the other waits for the row lock, re-checks the WHERE, and gets empty.
     *
     * @param paymentId recorded if the order has none yet (never overwritten); may be null
     * @return the order after the change, or empty if it was not in one of {@code from}
     */
    public Optional<Order> transition(UUID id, Collection<OrderStatus> from, OrderStatus to, String paymentId) {
        return jdbc.sql("""
                UPDATE orders
                   SET status = :to, payment_id = COALESCE(payment_id, CAST(:payment AS text)), updated_at = now()
                 WHERE id = :id AND status IN (:from)
                RETURNING %s
                """.formatted(COLUMNS))
                .param("to", to.name())
                .param("payment", paymentId)
                .param("id", id)
                .param("from", from.stream().map(Enum::name).toList())
                .query(OrderRepository::map)
                .optional();
    }

    /**
     * Orders in {@code status} last touched before {@code olderThan} ago, least recently touched first.
     * By {@code updated_at}, so a job that can't decide an order {@link #touch}es it and it moves to the
     * back: a few stuck orders can never starve the rest of the batch.
     */
    public List<Order> staleInStatus(OrderStatus status, Duration olderThan, int limit) {
        return jdbc.sql("SELECT " + COLUMNS + """
                 FROM orders
                 WHERE status = :status AND updated_at < now() - make_interval(secs => :age)
                 ORDER BY updated_at
                 LIMIT :limit
                """)
                .param("status", status.name())
                .param("age", olderThan.toMillis() / 1000.0)
                .param("limit", limit)
                .query(OrderRepository::map)
                .list();
    }

    /**
     * PAYMENT_PENDING orders the provider may never have heard of (every create attempt failed), created
     * between {@code minAge} and {@code maxAge} ago. Older ones are the timeout job's: past the payment
     * window, creating a payment would only give the customer something to pay for an order we expire.
     */
    public List<Order> pendingWithoutPayment(Duration minAge, Duration maxAge, int limit) {
        return jdbc.sql("SELECT " + COLUMNS + """
                 FROM orders
                 WHERE status = 'PAYMENT_PENDING' AND payment_id IS NULL
                   AND created_at < now() - make_interval(secs => :min)
                   AND created_at > now() - make_interval(secs => :max)
                 ORDER BY created_at
                 LIMIT :limit
                """)
                .param("min", minAge.toMillis() / 1000.0)
                .param("max", maxAge.toMillis() / 1000.0)
                .param("limit", limit)
                .query(OrderRepository::map)
                .list();
    }

    /** Moves an undecided order to the back of its job's queue (see {@link #staleInStatus}). */
    public void touch(UUID id) {
        jdbc.sql("UPDATE orders SET updated_at = now() WHERE id = :id").param("id", id).update();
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
                rs.getTimestamp("created_at").toInstant(),
                rs.getString("correlation_id"));
    }
}
