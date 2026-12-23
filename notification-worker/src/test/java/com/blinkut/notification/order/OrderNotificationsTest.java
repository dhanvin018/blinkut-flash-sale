package com.blinkut.notification.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.blinkut.notification.TestcontainersConfiguration;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.KafkaTemplate;

@SpringBootTest
@Import(TestcontainersConfiguration.class)
class OrderNotificationsTest {

    @Autowired OrderNotifications notifications;
    @Autowired KafkaTemplate<String, String> kafka;
    @Autowired JdbcClient jdbc;

    private static String event(UUID eventId, String type, UUID order) {
        return """
                {"event_id":"%s","event_type":"%s","event_version":1,"occurred_at":"%s","aggregate_id":"%s",
                 "order_id":"%s","reservation_id":"%s","store_id":"s","product_id":"p","qty":1}
                """.formatted(eventId, type, Instant.now(), order, order, UUID.randomUUID());
    }

    private int count(UUID order) {
        return jdbc.sql("SELECT count(*) FROM notifications WHERE order_id = :o").param("o", order)
                .query(Integer.class).single();
    }

    @Test
    void sameEventTwiceNotifiesOnce() {
        UUID order = UUID.randomUUID();
        String e = event(UUID.randomUUID(), "OrderConfirmed", order);
        assertThat(notifications.handle(e)).isTrue();
        assertThat(notifications.handle(e)).isFalse();
        assertThat(count(order)).isEqualTo(1);
    }

    @Test
    void intermediateStepsAreNotNotified() {
        UUID order = UUID.randomUUID();
        assertThat(notifications.handle(event(UUID.randomUUID(), "OrderPaid", order))).isFalse();
        assertThat(count(order)).isZero();
    }

    @Test
    void consumesFromTheBrokerAndSkipsGarbage() {
        UUID order = UUID.randomUUID();
        kafka.send("order.events", order.toString(), "garbage");
        kafka.send("order.events", order.toString(), event(UUID.randomUUID(), "OrderFailed", order));
        await().atMost(Duration.ofSeconds(15)).until(() -> count(order) == 1);
    }
}
