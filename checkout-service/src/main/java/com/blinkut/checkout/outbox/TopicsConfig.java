package com.blinkut.checkout.outbox;

import com.blinkut.checkout.order.Outbox;
import java.time.Duration;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.common.config.TopicConfig;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;

/**
 * The topic this service produces, and the one it consumes (ADR 0004): created at startup by Spring's KafkaAdmin if missing.
 * Declared explicitly so it never gets the broker's auto-create default of 1 partition. The consumed
 * topic is declared here too (same settings as its producer's copy; creating an existing topic is a
 * no-op), so a listener never starts on a missing topic, whichever service boots first.
 */
@Configuration
class TopicsConfig {

    @Bean
    NewTopic orderEvents() {
        return topic(Outbox.ORDER_EVENTS);
    }

    @Bean
    NewTopic inventoryEvents() {
        return topic("inventory.events");
    }

    private static NewTopic topic(String name) {
        return TopicBuilder.name(name)
                .partitions(6)
                .replicas(1) // single broker; a stated limitation (ADR 0004 consequences)
                .config(TopicConfig.RETENTION_MS_CONFIG, String.valueOf(Duration.ofDays(7).toMillis()))
                .build();
    }
}
