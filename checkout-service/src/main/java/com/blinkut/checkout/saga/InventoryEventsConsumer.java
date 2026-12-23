package com.blinkut.checkout.saga;

import com.blinkut.checkout.order.Order;
import com.blinkut.checkout.order.OrderRepository;
import java.util.Optional;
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
 * Checkout's side of ADR 0003 step 3 (backlog item 9): inventory's answer to OrderPaid. Code by Claude
 * (build mode, 2026-12-23). <b>Idempotent consumer</b>: dedupe row + order transition (+ its outbox
 * event) in one transaction; a redelivery finds the row and does nothing.
 */
@Component
class InventoryEventsConsumer {

    private static final Logger log = LoggerFactory.getLogger(InventoryEventsConsumer.class);
    static final String CONSUMER = "checkout-service";
    private static final Set<String> HANDLED = Set.of("ReservationConfirmed", "ReservationConfirmRejected");

    private final OrderSaga saga;
    private final OrderRepository orders;
    private final JdbcClient jdbc;
    private final JsonMapper json;
    private final TransactionTemplate tx;

    InventoryEventsConsumer(OrderSaga saga, OrderRepository orders, JdbcClient jdbc, JsonMapper json,
            PlatformTransactionManager txManager) {
        this.saga = saga;
        this.orders = orders;
        this.jdbc = jdbc;
        this.json = json;
        this.tx = new TransactionTemplate(txManager);
    }

    @KafkaListener(topics = "inventory.events", groupId = "checkout-service")
    void onMessage(ConsumerRecord<String, String> record) {
        JsonNode event = json.readTree(record.value());
        String type = Events.text(event, "event_type");
        if (!HANDLED.contains(type)) {
            return; // stock events are for the catalog read model
        }
        UUID eventId = Events.uuid(event, "event_id");
        UUID reservationId = Events.uuid(event, "reservation_id");

        tx.executeWithoutResult(status -> {
            int fresh = jdbc.sql("""
                    INSERT INTO processed_events (event_id, consumer) VALUES (:id, :consumer)
                    ON CONFLICT (event_id) DO NOTHING
                    """)
                    .param("id", eventId).param("consumer", CONSUMER).update();
            if (fresh == 0) {
                log.info("duplicate inventory event skipped event={} type={}", eventId, type);
                return;
            }
            // By reservation (UNIQUE), not the echoed order_id: the reservation is what inventory acted on.
            Optional<Order> order = orders.findByReservation(reservationId);
            if (order.isEmpty()) {
                log.error("{} for a reservation with no order reservation={}", type, reservationId);
                return;
            }
            if (type.equals("ReservationConfirmed")) {
                saga.reservationConfirmed(order.get().id());
            } else {
                saga.reservationRejected(order.get().id(), event.path("reason").asString("UNKNOWN"));
            }
        });
    }
}
