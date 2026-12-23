package com.blinkut.checkout.saga;

import static com.blinkut.checkout.order.OrderStatus.CANCELLED;
import static com.blinkut.checkout.order.OrderStatus.CONFIRMED;
import static com.blinkut.checkout.order.OrderStatus.EXPIRED;
import static com.blinkut.checkout.order.OrderStatus.FAILED;
import static com.blinkut.checkout.order.OrderStatus.PAID;
import static com.blinkut.checkout.order.OrderStatus.PAYMENT_PENDING;
import static com.blinkut.checkout.order.OrderStatus.REFUNDING;

import com.blinkut.checkout.order.Order;
import com.blinkut.checkout.order.OrderRepository;
import com.blinkut.checkout.order.OrderStatus;
import com.blinkut.checkout.order.Outbox;
import com.blinkut.checkout.webhook.PaymentEvent;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * The checkout saga's state machine (ADR 0003, backlog item 6). Code by Claude in build mode
 * (2026-12-23, at Dhanvin's request); spec: {@code CheckoutSagaTest}.
 *
 * <pre>
 * PAYMENT_PENDING ─success─▶ PAID ─ReservationConfirmed─▶ CONFIRMED
 *        │                    └──ConfirmRejected──▶ REFUNDING ─refund ok─▶ CANCELLED
 *        ├─failure─▶ FAILED            (OrderFailed: inventory releases)
 *        └─timeout─▶ EXPIRED           (OrderExpired: inventory releases)
 * EXPIRED / FAILED ─late success─▶ REFUNDING   (money taken, unit already back on sale)
 * </pre>
 *
 * <p>Every method runs <b>inside the caller's transaction</b> (webhook inbox, consumer dedupe, job), and
 * every change is a guarded {@link OrderRepository#transition}: the state change and its outbox event
 * commit together, and a duplicate or late message finds the order in another state and changes nothing.
 *
 * <p><b>Pivot</b>: inventory's confirm. Before it, failures compensate backwards (release, refund);
 * after it (CONFIRMED) nothing is undone.
 */
@Component
public class OrderSaga implements PaymentEventHandler {

    private static final Logger log = LoggerFactory.getLogger(OrderSaga.class);

    private final OrderRepository orders;
    private final Outbox outbox;
    private final JdbcClient jdbc;
    private final MeterRegistry meters;

    public OrderSaga(OrderRepository orders, Outbox outbox, JdbcClient jdbc, MeterRegistry meters) {
        this.orders = orders;
        this.outbox = outbox;
        this.jdbc = jdbc;
        this.meters = meters;
    }

    /** A new (deduplicated) payment outcome, from the webhook or from reconciliation. */
    @Override
    public void onPaymentEvent(PaymentEvent event) {
        switch (event.outcome()) {
            case SUCCEEDED -> paymentSucceeded(event.orderId(), event.paymentId());
            case FAILED -> paymentFailed(event.orderId(), event.paymentId());
        }
        jdbc.sql("UPDATE payment_events SET processed_at = now() WHERE event_id = :id")
                .param("id", event.eventId()).update();
    }

    void paymentSucceeded(UUID orderId, String paymentId) {
        Optional<Order> paid = move(orderId, List.of(PAYMENT_PENDING), PAID, paymentId);
        if (paid.isPresent()) {
            emit(paid.get(), "OrderPaid", Map.of("payment_id", String.valueOf(paid.get().paymentId())));
            return;
        }
        // Late success: we already gave up (EXPIRED) or saw a failure (FAILED), and inventory has released
        // or is releasing the unit. The customer paid for nothing: refund. Never "revive" the order: the
        // unit may already be someone else's.
        Optional<Order> refunding = move(orderId, List.of(EXPIRED, FAILED), REFUNDING, paymentId);
        if (refunding.isPresent()) {
            log.warn("late payment success order={} payment={} → refund", orderId, paymentId);
            return;
        }
        log.info("payment success ignored order={} (already past PAYMENT_PENDING)", orderId);
    }

    void paymentFailed(UUID orderId, String paymentId) {
        move(orderId, List.of(PAYMENT_PENDING), FAILED, paymentId)
                .ifPresentOrElse(o -> emit(o, "OrderFailed", Map.of()),
                        () -> log.info("payment failure ignored order={} (not PAYMENT_PENDING)", orderId));
    }

    /** Inventory confirmed the reservation (the pivot committed): the sale is final. */
    void reservationConfirmed(UUID orderId) {
        move(orderId, List.of(PAID), CONFIRMED, null)
                .ifPresentOrElse(o -> emit(o, "OrderConfirmed", Map.of()),
                        () -> log.info("ReservationConfirmed ignored order={} (not PAID)", orderId));
    }

    /** Inventory could not confirm (the hold expired or was released): the customer paid, so refund. */
    void reservationRejected(UUID orderId, String reason) {
        move(orderId, List.of(PAID), REFUNDING, null)
                .ifPresentOrElse(o -> log.warn("reservation rejected order={} reason={} → refund", orderId, reason),
                        () -> log.info("ConfirmRejected ignored order={} (not PAID)", orderId));
    }

    /** The payment-timeout job gave up, after cancelling the payment at the provider (or there was none). */
    boolean expire(UUID orderId) {
        return move(orderId, List.of(PAYMENT_PENDING), EXPIRED, null)
                .map(o -> {
                    emit(o, "OrderExpired", Map.of());
                    return true;
                }).orElse(false);
    }

    /**
     * PAID for too long: OrderPaid or inventory's reply was lost (consumer gave up, a bug). Send OrderPaid
     * again under a <b>new event id</b>, so inventory's dedupe lets it through; confirm is idempotent
     * (AlreadyConfirmed → ReservationConfirmed again), so a re-send can't double-confirm.
     *
     * <p>Guarded like a transition: PAID → PAID only bumps {@code updated_at} (the job's queue position),
     * and only if the order is still PAID, so it can't re-send for an order that moved on meanwhile.
     *
     * @return true if OrderPaid was sent again
     */
    boolean resendPaid(UUID orderId) {
        return orders.transition(orderId, List.of(PAID), PAID, null)
                .map(o -> {
                    emit(o, "OrderPaid", Map.of("payment_id", String.valueOf(o.paymentId())));
                    meters.counter("saga.paid.resent").increment();
                    log.warn("order {} still PAID after the timeout → OrderPaid sent again", orderId);
                    return true;
                }).orElse(false);
    }

    /** The provider confirmed the refund. */
    void refunded(UUID orderId) {
        move(orderId, List.of(REFUNDING), CANCELLED, null)
                .ifPresent(o -> emit(o, "OrderCancelled", Map.of("refunded", true)));
    }

    private Optional<Order> move(UUID orderId, List<OrderStatus> from, OrderStatus to, String paymentId) {
        Optional<Order> moved = orders.transition(orderId, from, to, paymentId);
        moved.ifPresent(o -> {
            meters.counter("saga.transitions", "to", to.name()).increment();
            log.info("order {} → {}", orderId, to);
        });
        return moved;
    }

    private void emit(Order o, String type, Map<String, Object> extra) {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("order_id", o.id());
        fields.put("reservation_id", o.reservationId());
        fields.put("store_id", o.storeId());
        fields.put("product_id", o.productId());
        fields.put("qty", o.qty());
        fields.putAll(extra);
        outbox.append(Outbox.ORDER_EVENTS, o.id().toString(), type, fields);
    }
}
