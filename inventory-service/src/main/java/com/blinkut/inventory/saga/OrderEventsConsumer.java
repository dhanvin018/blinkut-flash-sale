package com.blinkut.inventory.saga;

import com.blinkut.inventory.outbox.Outbox;
import com.blinkut.inventory.reservation.ConfirmResult;
import com.blinkut.inventory.reservation.ReleaseReason;
import com.blinkut.inventory.reservation.ReservationService;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Inventory's side of the checkout saga (ADR 0003 step 3, backlog item 9). Code by Claude (build mode,
 * 2026-12-23, at Dhanvin's request).
 *
 * <pre>
 * OrderPaid    → confirm()  → ReservationConfirmed | ReservationConfirmRejected (checkout refunds)
 * OrderFailed  → release(PAYMENT_FAILED)
 * OrderExpired → release(CANCELLED)        (checkout gave up on the payment)
 * anything else (OrderCreated, OrderCancelled) → ignored
 * </pre>
 *
 * <p><b>Idempotent consumer</b>: the dedupe row ({@code processed_events}), the reservation change and the
 * reply event commit in one transaction. A redelivered message (at-least-once relay, consumer restart
 * before the offset commit) finds its row and does nothing. {@code confirm()} and {@code release()}
 * join this transaction (REQUIRED propagation), so there is no window where the reservation changed but
 * the reply event or the dedupe row is missing.
 */
@Component
class OrderEventsConsumer {

    private static final Logger log = LoggerFactory.getLogger(OrderEventsConsumer.class);
    static final String CONSUMER = "inventory-service";
    private static final Set<String> HANDLED = Set.of("OrderPaid", "OrderFailed", "OrderExpired");

    private final ReservationService reservations;
    private final Outbox outbox;
    private final JdbcClient jdbc;
    private final JsonMapper json;
    private final TransactionTemplate tx;

    OrderEventsConsumer(ReservationService reservations, Outbox outbox, JdbcClient jdbc, JsonMapper json,
            PlatformTransactionManager txManager) {
        this.reservations = reservations;
        this.outbox = outbox;
        this.jdbc = jdbc;
        this.json = json;
        this.tx = new TransactionTemplate(txManager);
    }

    @KafkaListener(topics = "order.events", groupId = "inventory-service")
    void onMessage(ConsumerRecord<String, String> record) {
        JsonNode event = json.readTree(record.value());
        String type = Events.text(event, "event_type");
        if (!HANDLED.contains(type)) {
            return; // not ours; no dedupe row needed for an event we never act on
        }
        UUID eventId = Events.uuid(event, "event_id");
        UUID reservationId = Events.uuid(event, "reservation_id");
        String orderId = Events.text(event, "order_id");

        tx.executeWithoutResult(status -> {
            int fresh = jdbc.sql("""
                    INSERT INTO processed_events (event_id, consumer) VALUES (:id, :consumer)
                    ON CONFLICT (event_id) DO NOTHING
                    """)
                    .param("id", eventId).param("consumer", CONSUMER).update();
            if (fresh == 0) {
                log.info("duplicate order event skipped event={} type={}", eventId, type);
                return;
            }
            switch (type) {
                case "OrderPaid" -> confirm(reservationId, orderId);
                case "OrderFailed" -> release(reservationId, orderId, ReleaseReason.PAYMENT_FAILED);
                case "OrderExpired" -> release(reservationId, orderId, ReleaseReason.CANCELLED);
                default -> throw new IllegalStateException("unreachable: " + type);
            }
        });
    }

    private void confirm(UUID reservationId, String orderId) {
        ConfirmResult result = reservations.confirm(reservationId);
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("reservation_id", reservationId);
        fields.put("order_id", orderId);
        String type = switch (result) {
            // AlreadyConfirmed: a replayed OrderPaid with a new event id. Saying "confirmed" again is safe:
            // checkout's PAID → CONFIRMED is guarded, so a repeat changes nothing.
            case ConfirmResult.Confirmed c -> "ReservationConfirmed";
            case ConfirmResult.AlreadyConfirmed c -> "ReservationConfirmed";
            case ConfirmResult.Rejected r -> {
                fields.put("reason", r.why().name());
                yield "ReservationConfirmRejected";
            }
            // The customer paid for a reservation we don't have: refund, and shout.
            case ConfirmResult.NotFound n -> {
                fields.put("reason", "NOT_FOUND");
                log.error("OrderPaid for unknown reservation={} order={}", reservationId, orderId);
                yield "ReservationConfirmRejected";
            }
        };
        outbox.append(Outbox.INVENTORY_EVENTS, reservationId.toString(), type, fields);
        log.info("order paid → {} reservation={} order={}", type, reservationId, orderId);
    }

    private void release(UUID reservationId, String orderId, ReleaseReason reason) {
        // false = already released (sweeper first) or confirmed: an idempotent no-op either way.
        boolean released = reservations.release(reservationId, reason);
        log.info("order ended → release reservation={} order={} reason={} released={}",
                reservationId, orderId, reason, released);
    }
}
