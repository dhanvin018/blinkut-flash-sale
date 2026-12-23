package com.blinkut.checkout.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.blinkut.checkout.TestcontainersConfiguration;
import com.blinkut.checkout.order.Outbox;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The relay against a real Postgres and Redpanda. The scheduled runner is off here, so each test
 * decides when (and how many relays) publish.
 */
@SpringBootTest(properties = {"checkout.webhook.secret=test-only-secret", "outbox.relay.enabled=false"})
@Import(TestcontainersConfiguration.class)
class OutboxRelayTest {

    @Autowired OutboxRelay relay;
    @Autowired Outbox outbox;
    @Autowired JdbcClient jdbc;
    @Autowired PlatformTransactionManager txManager;
    @Autowired ConsumerFactory<String, String> consumers;
    @Autowired JsonMapper json;

    @Test
    @DisplayName("a committed event reaches order.events with its key, headers and envelope, and is marked published")
    void publishesCommittedEvent() {
        String key = UUID.randomUUID().toString();
        UUID eventId = inTx(() -> outbox.append(Outbox.ORDER_EVENTS, key, "OrderCreated", Map.of("qty", 2)));

        relay.publishPending();

        ConsumerRecord<String, String> rec = readUntil(Set.of(eventId)).getFirst();
        assertThat(rec.key()).isEqualTo(key);
        assertThat(header(rec, "event_type")).isEqualTo("OrderCreated");
        assertThat(header(rec, "event_id")).isEqualTo(eventId.toString());
        JsonNode body = json.readTree(rec.value());
        assertThat(body.get("event_id").asString()).isEqualTo(eventId.toString());
        assertThat(body.get("aggregate_id").asString()).isEqualTo(key);
        assertThat(body.get("qty").asInt()).isEqualTo(2);
        assertThat(publishedAt(eventId)).isNotNull();
    }

    @Test
    @DisplayName("an event appended in a rolled-back transaction never exists, so it can never be published")
    void rolledBackEventDoesNotExist() {
        UUID[] id = new UUID[1];
        new TransactionTemplate(txManager).executeWithoutResult(status -> {
            id[0] = outbox.append(Outbox.ORDER_EVENTS, "k", "OrderCreated", Map.of());
            status.setRollbackOnly(); // the business change failed
        });

        relay.publishPending();

        assertThat(jdbc.sql("SELECT count(*) FROM outbox WHERE event_id = :id").param("id", id[0])
                .query(Long.class).single()).isZero();
    }

    @Test
    @DisplayName("30 events for one key, committed one after another, are consumed in commit order")
    void keepsPerKeyOrder() {
        String key = UUID.randomUUID().toString();
        List<UUID> ids = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            int seq = i;
            ids.add(inTx(() -> outbox.append(Outbox.ORDER_EVENTS, key, "Step", Map.of("seq", seq))));
        }

        relay.publishPending();

        List<Integer> seen = readUntil(Set.copyOf(ids)).stream()
                .filter(r -> key.equals(r.key()))
                .map(r -> json.readTree(r.value()).get("seq").asInt())
                .toList();
        assertThat(seen).containsExactlyElementsOf(IntStream.range(0, 30).boxed().toList());
    }

    @Test
    @DisplayName("4 relays started at the same moment publish 250 events exactly once (the advisory lock)")
    void concurrentRelaysPublishOnce() throws Exception {
        List<UUID> ids = inTx(() -> IntStream.range(0, 250)
                .mapToObj(i -> outbox.append(Outbox.ORDER_EVENTS, "k" + (i % 7), "Bulk", Map.of("i", i)))
                .toList());

        CountDownLatch go = new CountDownLatch(1);
        List<Future<Integer>> results = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(4)) {
            for (int t = 0; t < 4; t++) {
                results.add(pool.submit(() -> {
                    go.await();
                    return relay.publishPending();
                }));
            }
            go.countDown();
        }
        int total = 0;
        for (Future<Integer> f : results) {
            total += f.get();
        }

        Map<String, Long> copies = readUntil(Set.copyOf(ids)).stream()
                .map(r -> header(r, "event_id"))
                .collect(Collectors.groupingBy(s -> s, Collectors.counting()));
        assertThat(total).isEqualTo(250);
        assertThat(copies).hasSize(250).allSatisfy((id, n) -> assertThat(n).as(id).isEqualTo(1L));
    }

    @Test
    @DisplayName("a send the broker rejects rolls the whole batch back: nothing is marked published, and it is retried")
    void failedSendRollsBack() {
        String key = UUID.randomUUID().toString();
        UUID bad = inTx(() -> outbox.append("not a valid topic!", key, "Broken", Map.of()));
        UUID good = inTx(() -> outbox.append(Outbox.ORDER_EVENTS, key, "Fine", Map.of()));
        try {
            assertThatThrownBy(relay::publishPending).isInstanceOf(RuntimeException.class);
            assertThat(publishedAt(bad)).isNull();
            // Head-of-line blocking: the good row behind the bad one waits too (publish order = id order).
            assertThat(publishedAt(good)).isNull();
        } finally {
            jdbc.sql("DELETE FROM outbox WHERE event_id = :id").param("id", bad).update();
        }

        relay.publishPending(); // the retry, once the poison row is gone

        assertThat(publishedAt(good)).isNotNull();
        assertThat(readUntil(Set.of(good))).hasSize(1);
    }

    // --- helpers -------------------------------------------------------------------------------

    private <T> T inTx(java.util.function.Supplier<T> work) {
        return new TransactionTemplate(txManager).execute(status -> work.get());
    }

    private Object publishedAt(UUID eventId) {
        return jdbc.sql("SELECT published_at FROM outbox WHERE event_id = :id").param("id", eventId)
                .query((rs, n) -> java.util.Optional.ofNullable(rs.getObject("published_at"))).single()
                .orElse(null); // single() rejects a null value itself
    }

    private static String header(ConsumerRecord<String, String> r, String name) {
        return new String(r.headers().lastHeader(name).value(), StandardCharsets.UTF_8);
    }

    /**
     * Reads order.events from the start with a fresh group until every expected event id was seen,
     * then one more quiet poll so duplicates sent right after are caught too. Returns the records
     * of the expected ids only (other tests' events are on the same topic).
     */
    private List<ConsumerRecord<String, String>> readUntil(Set<UUID> expected) {
        Set<String> want = expected.stream().map(UUID::toString).collect(Collectors.toSet());
        List<ConsumerRecord<String, String>> mine = new ArrayList<>();
        Map<String, Boolean> seen = new HashMap<>();
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        try (Consumer<String, String> c = consumers.createConsumer("test-" + UUID.randomUUID(), null, null)) {
            c.subscribe(List.of(Outbox.ORDER_EVENTS));
            boolean done = false;
            while (System.nanoTime() < deadline) {
                var batch = c.poll(Duration.ofMillis(500));
                for (ConsumerRecord<String, String> r : batch) {
                    String id = header(r, "event_id");
                    if (want.contains(id)) {
                        mine.add(r);
                        seen.put(id, true);
                    }
                }
                if (done && batch.isEmpty()) {
                    return mine;
                }
                done = seen.size() == want.size();
            }
        }
        throw new AssertionError("saw " + seen.size() + " of " + want.size() + " events within 30 s");
    }
}
