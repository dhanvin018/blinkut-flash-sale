package com.blinkut.checkout.outbox;

import com.blinkut.checkout.order.Outbox;
import java.time.Duration;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.common.config.TopicConfig;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;

/**
 * The topic this service produces (ADR 0004): created at startup by Spring's KafkaAdmin if missing.
 * Declared explicitly so it never gets the broker's auto-create default of 1 partition.
 */
@Configuration
class TopicsConfig {

    @Bean
    NewTopic orderEvents() {
        return TopicBuilder.name(Outbox.ORDER_EVENTS)
                .partitions(6)
                .replicas(1) // single broker; a stated limitation (ADR 0004 consequences)
                .config(TopicConfig.RETENTION_MS_CONFIG, String.valueOf(Duration.ofDays(7).toMillis()))
                .build();
    }
}
