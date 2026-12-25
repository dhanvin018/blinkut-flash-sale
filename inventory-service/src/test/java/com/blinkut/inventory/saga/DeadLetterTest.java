package com.blinkut.inventory.saga;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.blinkut.inventory.TestcontainersConfiguration;
import com.blinkut.inventory.reservation.ReservationService;
import com.blinkut.inventory.reservation.ReserveResult;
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
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.KafkaTemplate;

/**
 * ADR 0007: an event that can't be processed is parked with its reason, never lost, and works when sent back.
 * Retries are cut to 2 s here (5 min in production). Failures are real: a database trigger refuses the write.
 */
@SpringBootTest(properties = {"consumer.retry.max-elapsed=PT2S", "inventory.sweeper.enabled=false"})
@Import(TestcontainersConfiguration.class)
class DeadLetterTest {

    private static final Duration WAIT = Duration.ofSeconds(30);

    @Autowired ReservationService reservations;
    @Autowired JdbcClient jdbc;
    @Autowired KafkaTemplate<String, String> kafka;
    @Autowired ConsumerFactory<String, String> consumers;

    @Test
    @DisplayName("fails past its retries → parked unchanged; later events go on; replayed after the fix → applied once")
    void parkedThenReplayed() {
        String key = UUID.randomUUID().toString(); // one key: same partition, so the bad event is ahead of the good one
        UUID bad = hold();
        UUID good = hold();
        String badEvent = orderPaid(bad);
        breakConfirmOf(bad);
        try {
            kafka.send("order.events", key, badEvent).join();
            kafka.send("order.events", key, orderPaid(good)).join();

            await().atMost(WAIT).until(() -> status(good).equals("CONFIRMED"));
            assertThat(status(bad)).as("nothing half-applied").isEqualTo("HELD");
        } finally {
            jdbc.sql("DROP TRIGGER break_confirm ON reservation").update();
        }

        List<ConsumerRecord<String, String>> dead = parked(key);
        assertThat(dead).hasSize(1);
        assertThat(dead.getFirst().value()).isEqualTo(badEvent);
        assertThat(header(dead.getFirst(), "dlq-error")).contains("database says no");
        assertThat(header(dead.getFirst(), "dlq-origin")).startsWith("order.events/");

        // What deploy/dlq.sh replay does, and a second time, as after a crash between send and bookmark.
        kafka.send("order.events", key, dead.getFirst().value()).join();
        kafka.send("order.events", key, dead.getFirst().value()).join();
        await().atMost(WAIT).until(() -> status(bad).equals("CONFIRMED"));
        await().during(Duration.ofSeconds(1)).atMost(WAIT).until(() -> replies(bad) == 1);
    }

    @Test
    @DisplayName("malformed → parked at once with the reason")
    void malformedIsParked() {
        String key = UUID.randomUUID().toString();
        kafka.send("order.events", key, "this is not json").join();
        await().atMost(WAIT).until(() -> parked(key).size() == 1);
        assertThat(parked(key).getFirst().value()).isEqualTo("this is not json");
    }

    // --- helpers -------------------------------------------------------------------------

    private void breakConfirmOf(UUID reservation) {
        jdbc.sql("""
                CREATE OR REPLACE FUNCTION break_confirm() RETURNS trigger LANGUAGE plpgsql AS
                $$ BEGIN RAISE EXCEPTION 'database says no'; END $$
                """).update();
        jdbc.sql("CREATE TRIGGER break_confirm BEFORE UPDATE ON reservation FOR EACH ROW WHEN (OLD.id = '"
                + reservation + "') EXECUTE FUNCTION break_confirm()").update();
    }

    private UUID hold() {
        String store = "s-" + UUID.randomUUID();
        jdbc.sql("INSERT INTO stock (store_id, product_id, available) VALUES (:s, 'p1', 1)").param("s", store).update();
        return ((ReserveResult.Reserved) reservations.reserve("u", store, "p1", 1)).reservationId();
    }

    private static String orderPaid(UUID reservation) {
        return "{\"event_id\":\"" + UUID.randomUUID() + "\",\"event_type\":\"OrderPaid\",\"event_version\":1,"
                + "\"order_id\":\"" + UUID.randomUUID() + "\",\"reservation_id\":\"" + reservation + "\"}";
    }

    private String status(UUID r) {
        return jdbc.sql("SELECT status FROM reservation WHERE id = :r").param("r", r).query(String.class).single();
    }

    private int replies(UUID r) {
        return jdbc.sql("SELECT count(*) FROM outbox WHERE event_type = 'ReservationConfirmed' AND msg_key = :r")
                .param("r", r.toString()).query(Integer.class).single();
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
