package com.blinkut.checkout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import com.blinkut.checkout.saga.SagaJobs;
import com.blinkut.checkout.contract.EventContract;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.client.RestClient;

/**
 * The checkout saga (ADR 0003, backlog item 7): webhook → transitions → outbox, inventory's replies over
 * the real broker, and the timeout / refund jobs against a scripted provider. The jobs' scheduler is off:
 * each test runs a job itself, so nothing races the assertions except what the test starts on purpose.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "checkout.webhook.secret=" + CheckoutSagaTest.SECRET,
        "checkout.saga.jobs.enabled=false",
        "checkout.saga.batch-size=500"})
@Import(TestcontainersConfiguration.class)
class CheckoutSagaTest {

    static final String SECRET = "test-only-secret";
    static final FakeUpstreams UP = new FakeUpstreams();

    @DynamicPropertySource
    static void upstreams(DynamicPropertyRegistry r) {
        r.add("services.inventory-url", UP::url);
        r.add("services.payment-url", UP::url);
    }

    @AfterAll
    static void stop() {
        UP.close();
    }

    @LocalServerPort int port;
    @Autowired JdbcClient jdbc;
    @Autowired SagaJobs jobs;
    @Autowired KafkaTemplate<String, String> kafka;
    RestClient http;

    @BeforeEach
    void setUp() {
        http = RestClient.create("http://localhost:" + port);
        UP.reset();
    }

    @Test
    @DisplayName("happy path: success webhook → PAID + OrderPaid; ReservationConfirmed → CONFIRMED; the redelivered reply changes nothing")
    void happyPath() {
        UUID order = order("PAYMENT_PENDING", null, Duration.ZERO);

        assertThat(webhook(order, "payment.succeeded").status()).isEqualTo(200);
        assertThat(status(order)).isEqualTo("PAID");
        assertThat(outbox(order)).containsExactly("OrderPaid");
        assertThat(paymentId(order)).as("recorded from the webhook").isEqualTo("pay-" + order);

        UUID reply = UUID.randomUUID();
        inventoryReply(reply, order, "ReservationConfirmed", null);
        await().atMost(Duration.ofSeconds(20)).until(() -> status(order).equals("CONFIRMED"));
        inventoryReply(reply, order, "ReservationConfirmed", null); // same event id: a redelivery
        inventoryReply(UUID.randomUUID(), order, "ReservationConfirmed", null); // a replay: new id, same fact

        await().during(Duration.ofSeconds(2)).atMost(Duration.ofSeconds(10)).until(() -> status(order).equals("CONFIRMED"));
        assertThat(outbox(order)).containsExactly("OrderPaid", "OrderConfirmed");
    }

    @Test
    @DisplayName("failed payment → FAILED + OrderFailed (inventory releases); another failure event → no second OrderFailed")
    void failedPayment() {
        UUID order = order("PAYMENT_PENDING", null, Duration.ZERO);

        webhook(order, "payment.failed");
        webhook(order, "payment.failed");

        assertThat(status(order)).isEqualTo("FAILED");
        assertThat(outbox(order)).containsExactly("OrderFailed");
    }

    @Test
    @DisplayName("paid, but inventory rejects (hold expired) → REFUNDING → refund at the provider → CANCELLED")
    void rejectedAfterPaymentIsRefunded() {
        UUID order = order("PAYMENT_PENDING", null, Duration.ZERO);
        UP.paymentStatus.put(order, "SUCCEEDED");
        webhook(order, "payment.succeeded");

        inventoryReply(UUID.randomUUID(), order, "ReservationConfirmRejected", "EXPIRED");
        await().atMost(Duration.ofSeconds(20)).until(() -> status(order).equals("REFUNDING"));
        jobs.refundPending();

        assertThat(status(order)).isEqualTo("CANCELLED");
        assertThat(UP.refunds).containsExactly(order);
        assertThat(UP.paymentStatus.get(order)).isEqualTo("REFUNDED");
        assertThat(outbox(order)).containsExactly("OrderPaid", "OrderCancelled");
    }

    @Test
    @DisplayName("timeout, provider still PENDING → cancel the payment first, then EXPIRED + OrderExpired")
    void timeoutCancelsThenExpires() {
        UUID order = order("PAYMENT_PENDING", "pay-" + UUID.randomUUID(), Duration.ofMinutes(3));
        UP.paymentStatus.put(order, "PENDING");

        jobs.expireOverdue();

        assertThat(UP.cancels).containsExactly(order);
        assertThat(status(order)).isEqualTo("EXPIRED");
        assertThat(outbox(order)).containsExactly("OrderExpired");
    }

    @Test
    @DisplayName("timeout, the webhook was lost but the provider says SUCCEEDED → reconciled to PAID, once")
    void lostWebhookIsReconciled() {
        UUID order = order("PAYMENT_PENDING", null, Duration.ofMinutes(3));
        UP.paymentStatus.put(order, "SUCCEEDED");

        jobs.expireOverdue();
        jobs.expireOverdue();

        assertThat(status(order)).isEqualTo("PAID");
        assertThat(outbox(order)).containsExactly("OrderPaid");
        assertThat(UP.cancels).as("never cancel a payment that succeeded").isEmpty();
        assertThat(jdbc.sql("SELECT event_id FROM payment_events WHERE order_id = :o").param("o", order)
                .query(String.class).list()).containsExactly("reconcile:pay-" + order + ":SUCCEEDED");
    }

    @Test
    @DisplayName("timeout, the provider never got a payment and we have no payment id → nothing can be charged → EXPIRED")
    void noPaymentEverCreatedExpires() {
        UUID order = order("PAYMENT_PENDING", null, Duration.ofMinutes(3));

        jobs.expireOverdue();

        assertThat(status(order)).isEqualTo("EXPIRED");
    }

    @Test
    @DisplayName("timeout, we hold a payment id the provider doesn't know → money unknown → stays PENDING (DECISIONS #52), moved to the back")
    void unknownPaymentStaysPending() {
        UUID order = order("PAYMENT_PENDING", "pay-lost", Duration.ofMinutes(3));

        jobs.expireOverdue();

        assertThat(status(order)).isEqualTo("PAYMENT_PENDING");
        assertThat(jdbc.sql("SELECT updated_at > now() - interval '1 minute' FROM orders WHERE id = :o")
                .param("o", order).query(Boolean.class).single()).as("touched").isTrue();
    }

    @Test
    @DisplayName("success webhook after we expired the order → REFUNDING (never revived) → CANCELLED; no OrderPaid")
    void lateSuccessAfterExpiryIsRefunded() {
        UUID order = order("EXPIRED", null, Duration.ZERO);
        UP.paymentStatus.put(order, "SUCCEEDED");

        webhook(order, "payment.succeeded");
        assertThat(status(order)).isEqualTo("REFUNDING");
        jobs.refundPending();

        assertThat(status(order)).isEqualTo("CANCELLED");
        assertThat(outbox(order)).containsExactly("OrderCancelled");
    }

    @Test
    @DisplayName("refund the provider can't do yet → stays REFUNDING, retried later (not CANCELLED without the money back)")
    void refundRetriedUntilDone() {
        UUID order = order("REFUNDING", null, Duration.ZERO); // payment id looked up by order
        UP.paymentsDown = true;

        jobs.refundPending();
        assertThat(status(order)).isEqualTo("REFUNDING");

        UP.paymentsDown = false;
        UP.paymentStatus.put(order, "SUCCEEDED");
        jdbc.sql("UPDATE orders SET updated_at = now() - interval '1 minute' WHERE id = :o").param("o", order).update();
        jobs.refundPending();
        assertThat(status(order)).isEqualTo("CANCELLED");
    }

    @Test
    @DisplayName("a webhook stored but never applied (crash, or the old placeholder) → the inbox drain applies it once")
    void inboxDrainAppliesLeftBehindEvents() {
        UUID order = order("PAYMENT_PENDING", null, Duration.ZERO);
        jdbc.sql("""
                INSERT INTO payment_events (event_id, order_id, outcome, payment_id, raw_body, received_at)
                VALUES (:e, :o, 'SUCCEEDED', 'pay-x', '{}', now() - interval '1 minute')
                """).param("e", "evt_" + UUID.randomUUID()).param("o", order).update();

        jobs.drainInbox();
        jobs.drainInbox();

        assertThat(status(order)).isEqualTo("PAID");
        assertThat(outbox(order)).containsExactly("OrderPaid");
    }

    @Test
    @DisplayName("race: success webhooks vs 4 timeout jobs on 20 overdue orders → no success is ever lost (PAID, or EXPIRED → REFUNDING)")
    void webhookRacingTimeoutNeverLosesMoney() throws Exception {
        List<UUID> orders = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            UUID o = order("PAYMENT_PENDING", null, Duration.ofMinutes(3));
            UP.paymentStatus.put(o, "PENDING"); // the job will cancel; the webhook says success: worst case
            orders.add(o);
        }
        CountDownLatch go = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(24)) {
            List<Future<?>> fs = new ArrayList<>();
            for (UUID o : orders) {
                fs.add(pool.submit(() -> {
                    go.await();
                    return webhook(o, "payment.succeeded");
                }));
            }
            for (int j = 0; j < 4; j++) {
                fs.add(pool.submit(() -> {
                    go.await();
                    return jobs.expireOverdue();
                }));
            }
            go.countDown();
            for (Future<?> f : fs) {
                f.get(60, TimeUnit.SECONDS);
            }
        }

        for (UUID o : orders) {
            String s = status(o);
            assertThat(s).as("order %s", o).isIn("PAID", "REFUNDING");
            List<String> events = outbox(o);
            // Exactly one story per order: paid first (OrderPaid), or expired first and then refunded.
            assertThat(events).as("order %s", o).isIn(List.of("OrderPaid"), List.of("OrderExpired"));
            assertThat(s.equals("PAID")).isEqualTo(events.equals(List.of("OrderPaid")));
        }
    }

    @Test
    @DisplayName("PAID with no inventory reply past the timeout → OrderPaid sent again (new event id), once per timeout; the reply then confirms")
    void stalePaidIsResent() {
        UUID stale = order("PAID", "pay-x", Duration.ofMinutes(2));
        UUID fresh = order("PAID", "pay-y", Duration.ZERO);

        jobs.resendStalePaid();
        jobs.resendStalePaid(); // the first resend touched the order: not due again yet

        assertThat(outbox(stale)).containsExactly("OrderPaid");
        assertThat(jdbc.sql("SELECT payload->>'payment_id' FROM outbox WHERE msg_key = :k")
                .param("k", stale.toString()).query(String.class).single()).isEqualTo("pay-x");
        assertThat(outbox(fresh)).as("still inside its window").isEmpty();
        assertThat(status(stale)).isEqualTo("PAID");

        inventoryReply(UUID.randomUUID(), stale, "ReservationConfirmed", null);
        await().atMost(Duration.ofSeconds(20)).until(() -> status(stale).equals("CONFIRMED"));
        jobs.resendStalePaid();
        assertThat(outbox(stale)).containsExactly("OrderPaid", "OrderConfirmed");
    }

    @Test
    @DisplayName("provider down at checkout → the job retries creating the payment while the order is in its window; not for new or overdue orders")
    void paymentCreateIsRetriedInTheBackground() {
        UUID retry = order("PAYMENT_PENDING", null, Duration.ofSeconds(30));
        UUID overdue = order("PAYMENT_PENDING", null, Duration.ofMinutes(3));
        UUID fresh = order("PAYMENT_PENDING", null, Duration.ZERO);

        UP.paymentsDown = true;
        jobs.createMissingPayments();
        assertThat(hasPaymentId(retry)).as("provider still down").isFalse();

        UP.paymentsDown = false;
        jobs.createMissingPayments();

        assertThat(hasPaymentId(retry)).isTrue();
        assertThat(UP.paymentCreates).anyMatch(b -> b.contains(retry.toString()));
        assertThat(UP.paymentCreates).as("overdue: the timeout job's; fresh: the request's own attempt")
                .noneMatch(b -> b.contains(overdue.toString()) || b.contains(fresh.toString()));
        assertThat(status(retry)).isEqualTo("PAYMENT_PENDING");
    }

    // --- helpers -------------------------------------------------------------------------

    private boolean hasPaymentId(UUID order) {
        return jdbc.sql("SELECT payment_id IS NOT NULL FROM orders WHERE id = :o")
                .param("o", order).query(Boolean.class).single();
    }

    private UUID order(String status, String paymentId, Duration age) {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO orders (id, user_id, reservation_id, store_id, product_id, qty, amount, status,
                                    payment_id, created_at, updated_at)
                VALUES (:id, 'alice', :r, 's1', 'p1', 1, 100, :status, :pay,
                        now() - make_interval(secs => :age), now() - make_interval(secs => :age))
                """)
                .param("id", id).param("r", UUID.randomUUID()).param("status", status)
                .param("pay", paymentId).param("age", (double) age.toSeconds()).update();
        return id;
    }

    private String status(UUID order) {
        return jdbc.sql("SELECT status FROM orders WHERE id = :o").param("o", order).query(String.class).single();
    }

    private String paymentId(UUID order) {
        return jdbc.sql("SELECT payment_id FROM orders WHERE id = :o").param("o", order).query(String.class).single();
    }

    /** Producer side of the contract (M1, O11): every event the saga wrote matches docs/events. */
    @AfterEach
    void everyOrderEventMatchesItsSchema() {
        for (String payload : jdbc.sql("SELECT payload::text FROM outbox").query(String.class).list()) {
            assertThat(EventContract.problems(payload)).as(payload).isEmpty();
        }
    }

    private List<String> outbox(UUID order) {
        return jdbc.sql("SELECT event_type FROM outbox WHERE msg_key = :k ORDER BY id")
                .param("k", order.toString()).query(String.class).list();
    }

    private UUID reservationOf(UUID order) {
        return jdbc.sql("SELECT reservation_id FROM orders WHERE id = :o").param("o", order).query(UUID.class).single();
    }

    private void inventoryReply(UUID eventId, UUID order, String type, String reason) {
        UUID r = reservationOf(order);
        String json = "{\"event_id\":\"" + eventId + "\",\"event_type\":\"" + type + "\",\"event_version\":1,"
                + "\"occurred_at\":\"" + java.time.Instant.now() + "\",\"aggregate_id\":\"" + r + "\","
                + "\"reservation_id\":\"" + r + "\",\"order_id\":\"" + order + "\""
                + (reason == null ? "" : ",\"reason\":\"" + reason + "\"") + "}";
        // Consumer side of the contract: what checkout is tested with is what the schema promises.
        assertThat(EventContract.problems(json)).as(json).isEmpty();
        kafka.send("inventory.events", r.toString(), json).join();
    }

    record Resp(int status, String body) {}

    private Resp webhook(UUID order, String type) {
        String body = "{\"eventId\":\"evt_" + UUID.randomUUID() + "\",\"type\":\"" + type + "\",\"paymentId\":\"pay-"
                + order + "\",\"orderId\":\"" + order + "\",\"amount\":100}";
        long t = System.currentTimeMillis() / 1000;
        return http.post().uri("/api/payments/webhook")
                .header("X-Signature", sign(t, body))
                .contentType(MediaType.APPLICATION_JSON)
                .body(body.getBytes(StandardCharsets.UTF_8))
                .exchange((q, s) -> new Resp(s.getStatusCode().value(),
                        new String(s.getBody().readAllBytes(), StandardCharsets.UTF_8)));
    }

    private static String sign(long t, String body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return "t=" + t + ",v1=" + HexFormat.of().formatHex(
                    mac.doFinal((t + "." + body).getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
