package com.blinkut.inventory.outbox;

import static org.assertj.core.api.Assertions.assertThat;

import com.blinkut.inventory.TestcontainersConfiguration;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Inventory's copy of the relay, end to end with the scheduled runner on (the default). The full
 * behaviour suite (ordering, 4 concurrent relays, rollback on a failed send) runs against checkout's
 * identical copy (DECISIONS #61).
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class OutboxRelayTest {

    @Autowired Outbox outbox;
    @Autowired PlatformTransactionManager txManager;
    @Autowired ConsumerFactory<String, String> consumers;

    @Test
    @DisplayName("a committed inventory event reaches inventory.events, keyed by storeId:productId, with no one calling the relay")
    void runnerPublishesToInventoryEvents() {
        String key = "s1:" + UUID.randomUUID();
        UUID id = new TransactionTemplate(txManager).execute(s ->
                outbox.append(Outbox.INVENTORY_EVENTS, key, "StockReserved", Map.of("available", 4)));

        List<ConsumerRecord<String, String>> mine = new ArrayList<>();
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        try (Consumer<String, String> c = consumers.createConsumer("test-" + UUID.randomUUID(), null, null)) {
            c.subscribe(List.of(Outbox.INVENTORY_EVENTS));
            while (mine.isEmpty() && System.nanoTime() < deadline) {
                for (ConsumerRecord<String, String> r : c.poll(Duration.ofMillis(500))) {
                    if (id.toString().equals(new String(r.headers().lastHeader("event_id").value(),
                            StandardCharsets.UTF_8))) {
                        mine.add(r);
                    }
                }
            }
        }

        assertThat(mine).hasSize(1);
        assertThat(mine.getFirst().key()).isEqualTo(key);
        assertThat(mine.getFirst().value()).contains("\"available\": 4");
    }
}
