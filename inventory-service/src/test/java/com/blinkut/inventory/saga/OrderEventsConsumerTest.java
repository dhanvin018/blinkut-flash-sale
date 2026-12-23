package com.blinkut.inventory.saga;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.blinkut.inventory.TestcontainersConfiguration;
import com.blinkut.inventory.reservation.ReservationService;
import com.blinkut.inventory.reservation.ReserveResult;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.KafkaTemplate;

/**
 * Inventory's saga consumer over the real broker (ADR 0003 step 3): OrderPaid → confirm → reply event;
 * OrderFailed / OrderExpired → release. The sweeper is off, so an expired hold stays HELD and the
 * EXPIRED rejection path is reachable.
 */
@SpringBootTest(properties = "inventory.sweeper.enabled=false")
@Import(TestcontainersConfiguration.class)
class OrderEventsConsumerTest {

    private static final Duration WAIT = Duration.ofSeconds(20);

    @Autowired ReservationService reservations;
    @Autowired JdbcClient jdbc;
    @Autowired KafkaTemplate<String, String> kafka;
    String store;

    @BeforeEach
    void stock() {
        store = "s-" + UUID.randomUUID();
        jdbc.sql("INSERT INTO stock (store_id, product_id, available) VALUES (:s, 'p1', 5)").param("s", store).update();
    }

    @Test
    @DisplayName("OrderPaid → CONFIRMED + ReservationConfirmed; the same event redelivered → applied once")
    void paidConfirms() {
        UUID r = hold();
        UUID event = UUID.randomUUID();

        send(event, "OrderPaid", r);
        await().atMost(WAIT).until(() -> replies(r).size() == 1);
        send(event, "OrderPaid", r);
        send(UUID.randomUUID(), "OrderCreated", r); // not ours: ignored
        await().during(Duration.ofSeconds(2)).atMost(WAIT).until(() -> replies(r).size() == 1);

        assertThat(status(r)).isEqualTo("CONFIRMED");
        assertThat(replies(r)).containsExactly("ReservationConfirmed");
        assertThat(available()).as("confirm doesn't touch stock").isEqualTo(4);
    }

    @Test
    @DisplayName("OrderPaid for a hold past its TTL (not swept yet) → ReservationConfirmRejected EXPIRED, not confirmed")
    void paidButExpiredIsRejected() {
        UUID r = hold();
        jdbc.sql("UPDATE reservation SET created_at = now() - interval '10 minutes', expires_at = now() - interval '5 minutes' WHERE id = :r")
                .param("r", r).update();

        send(UUID.randomUUID(), "OrderPaid", r);
        await().atMost(WAIT).until(() -> !replies(r).isEmpty());

        assertThat(replies(r)).containsExactly("ReservationConfirmRejected");
        assertThat(reason(r)).isEqualTo("EXPIRED");
        assertThat(status(r)).isEqualTo("HELD");
    }

    @Test
    @DisplayName("OrderPaid for a released hold → rejected RELEASED; for an unknown reservation → rejected NOT_FOUND")
    void paidButGoneIsRejected() {
        UUID released = hold();
        reservations.release(released, com.blinkut.inventory.reservation.ReleaseReason.EXPIRED);
        UUID unknown = UUID.randomUUID();

        send(UUID.randomUUID(), "OrderPaid", released);
        send(UUID.randomUUID(), "OrderPaid", unknown);
        await().atMost(WAIT).until(() -> !replies(released).isEmpty() && !replies(unknown).isEmpty());

        assertThat(reason(released)).isEqualTo("RELEASED");
        assertThat(reason(unknown)).isEqualTo("NOT_FOUND");
    }

    @Test
    @DisplayName("OrderFailed → released PAYMENT_FAILED, stock back; OrderExpired → released CANCELLED; no reply events")
    void failedAndExpiredRelease() {
        UUID failed = hold();
        UUID expired = hold();

        send(UUID.randomUUID(), "OrderFailed", failed);
        send(UUID.randomUUID(), "OrderExpired", expired);
        await().atMost(WAIT).until(() -> status(failed).equals("RELEASED") && status(expired).equals("RELEASED"));

        assertThat(releaseReason(failed)).isEqualTo("PAYMENT_FAILED");
        assertThat(releaseReason(expired)).isEqualTo("CANCELLED");
        assertThat(available()).isEqualTo(5);
        assertThat(replies(failed)).isEmpty();
    }

    @Test
    @DisplayName("a malformed event is skipped at once, not retried forever: the next event on the partition still goes through")
    void malformedEventDoesNotBlock() {
        UUID r = hold();
        kafka.send("order.events", r.toString(), "{\"event_type\":\"OrderPaid\",\"event_id\":\"not-a-uuid\"}").join();
        kafka.send("order.events", r.toString(), "this is not json").join();
        send(UUID.randomUUID(), "OrderPaid", r);

        await().atMost(WAIT).until(() -> status(r).equals("CONFIRMED"));
    }

    // --- helpers -------------------------------------------------------------------------

    private UUID hold() {
        return ((ReserveResult.Reserved) reservations.reserve("u-" + UUID.randomUUID(), store, "p1", 1)).reservationId();
    }

    private void send(UUID eventId, String type, UUID reservation) {
        send(eventId, type, reservation, "corr-" + eventId);
    }

    private void send(UUID eventId, String type, UUID reservation, String correlationId) {
        String json = "{\"event_id\":\"" + eventId + "\",\"event_type\":\"" + type + "\",\"event_version\":1,"
                + "\"correlation_id\":\"" + correlationId + "\","
                + "\"order_id\":\"" + UUID.randomUUID() + "\",\"reservation_id\":\"" + reservation + "\"}";
        kafka.send("order.events", reservation.toString(), json).join();
    }

    @Test
    @DisplayName("M7: the reply event carries the correlation_id of the event that caused it")
    void correlationIdFlowsFromEventToReply() {
        UUID r = hold();
        send(UUID.randomUUID(), "OrderPaid", r, "checkout-req-42");
        await().atMost(WAIT).until(() -> replies(r).size() == 1);
        String correlation = jdbc.sql("""
                SELECT payload->>'correlation_id' FROM outbox
                 WHERE msg_key = :k AND event_type = 'ReservationConfirmed'
                """).param("k", r.toString()).query(String.class).single();
        assertThat(correlation).isEqualTo("checkout-req-42");
    }

    private List<String> replies(UUID reservation) {
        return jdbc.sql("SELECT event_type FROM outbox WHERE msg_key = :k ORDER BY id")
                .param("k", reservation.toString()).query(String.class).list();
    }

    private String reason(UUID reservation) {
        return jdbc.sql("SELECT payload ->> 'reason' FROM outbox WHERE msg_key = :k")
                .param("k", reservation.toString()).query(String.class).single();
    }

    private String status(UUID r) {
        return jdbc.sql("SELECT status FROM reservation WHERE id = :r").param("r", r).query(String.class).single();
    }

    private String releaseReason(UUID r) {
        return jdbc.sql("SELECT release_reason FROM reservation WHERE id = :r").param("r", r).query(String.class).single();
    }

    private int available() {
        return jdbc.sql("SELECT available FROM stock WHERE store_id = :s").param("s", store).query(Integer.class).single();
    }
}
