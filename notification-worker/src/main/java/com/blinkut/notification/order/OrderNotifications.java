package com.blinkut.notification.order;

import io.micrometer.core.instrument.MeterRegistry;
import java.util.Map;
import java.util.UUID;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Notification worker (brief architecture): tells the customer how their order ended. The "send" is a
 * structured log line plus a row; a real channel (SMS, push) would be called after the insert wins, so a
 * duplicate event never sends twice (DECISIONS #92).
 */
@Component
class OrderNotifications {

    private static final Logger log = LoggerFactory.getLogger(OrderNotifications.class);

    static final Map<String, String> MESSAGES = Map.of(
            "OrderConfirmed", "Your order is confirmed.",
            "OrderFailed", "Payment failed. Your items were released and you were not charged.",
            "OrderExpired", "Your reservation expired before payment completed.",
            "OrderCancelled", "Your order was cancelled and your payment refunded.");

    private final JdbcClient jdbc;
    private final JsonMapper json;
    private final MeterRegistry meters;

    OrderNotifications(JdbcClient jdbc, JsonMapper json, MeterRegistry meters) {
        this.jdbc = jdbc;
        this.json = json;
        this.meters = meters;
    }

    @KafkaListener(topics = "order.events", groupId = "notification-worker")
    void onMessage(ConsumerRecord<String, String> record) {
        handle(record.value());
    }

    /** @return true if a notification was sent, false for a duplicate or an event we don't notify on */
    boolean handle(String payload) {
        JsonNode event = json.readTree(payload);
        String type = event.path("event_type").asString("");
        String message = MESSAGES.get(type);
        if (message == null) {
            return false; // OrderCreated, OrderPaid: intermediate steps, not news for the customer
        }
        UUID eventId = UUID.fromString(event.path("event_id").asString());
        UUID orderId = UUID.fromString(event.path("order_id").asString());
        int inserted = jdbc.sql("""
                INSERT INTO notifications (event_id, order_id, kind, message)
                VALUES (:e, :o, :k, :m) ON CONFLICT (event_id) DO NOTHING
                """)
                .param("e", eventId).param("o", orderId).param("k", type).param("m", message)
                .update();
        if (inserted == 0) {
            log.info("duplicate {} skipped event={} order={}", type, eventId, orderId);
            return false;
        }
        meters.counter("notifications.sent", "kind", type).increment();
        log.info("notification sent kind={} order={} message=\"{}\"", type, orderId, message);
        return true;
    }
}
