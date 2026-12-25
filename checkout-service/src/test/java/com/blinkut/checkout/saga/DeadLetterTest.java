package com.blinkut.checkout.saga;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.blinkut.checkout.TestcontainersConfiguration;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.TopicPartition;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.KafkaTemplate;

/** ADR 0007: this service parks what it can't process in its own dead-letter topic, with the reason. */
@SpringBootTest(properties = "checkout.webhook.secret=test-secret")
@Import(TestcontainersConfiguration.class)
class DeadLetterTest {

    @Autowired KafkaTemplate<String, String> kafka;
    @Autowired ConsumerFactory<String, String> consumers;

    @Test
    @DisplayName("malformed event → parked in checkout-service.dlq, value unchanged")
    void malformedIsParked() {
        String key = UUID.randomUUID().toString();
        kafka.send("inventory.events", key, "this is not json").join();

        await().atMost(Duration.ofSeconds(30)).until(() -> parked(key).size() == 1);
        ConsumerRecord<String, String> dead = parked(key).getFirst();
        assertThat(dead.topic()).isEqualTo("checkout-service.dlq");
        assertThat(dead.value()).isEqualTo("this is not json");
        assertThat(header(dead, "dlq-error")).isNotBlank();
        assertThat(header(dead, "dlq-origin")).startsWith("inventory.events/");
    }

    /** Reads the dead-letter topic from start to its current end and returns the events with this key. */
    private List<ConsumerRecord<String, String>> parked(String key) {
        List<ConsumerRecord<String, String>> found = new ArrayList<>();
        TopicPartition topic = new TopicPartition(ConsumerConfig.DEAD_LETTERS, 0);
        try (var consumer = consumers.createConsumer("test-" + UUID.randomUUID(), null)) {
            consumer.assign(List.of(topic));
            consumer.seekToBeginning(List.of(topic));
            long end = consumer.endOffsets(List.of(topic)).get(topic);
            while (consumer.position(topic) < end) {
                consumer.poll(Duration.ofMillis(200)).forEach(r -> {
                    if (key.equals(r.key())) {
                        found.add(r);
                    }
                });
            }
        }
        return found;
    }

    private static String header(ConsumerRecord<String, String> r, String name) {
        return new String(r.headers().lastHeader(name).value(), StandardCharsets.UTF_8);
    }
}
