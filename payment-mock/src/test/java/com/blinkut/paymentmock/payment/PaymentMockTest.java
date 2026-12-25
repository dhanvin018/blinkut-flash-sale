package com.blinkut.paymentmock.payment;

import static org.assertj.core.api.Assertions.assertThat;

import com.blinkut.paymentmock.TestcontainersConfiguration;
import com.blinkut.paymentmock.webhook.WebhookSigner;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.client.RestClient;

/**
 * The provider's contract over HTTP, with a real webhook receiver. Outcomes are made deterministic per
 * class with the rates (here: always succeed, never duplicate); {@link PaymentMockFailureTest} covers
 * failures and duplicates. The secret is a test-only value, not the deployment's.
 */
@Import(TestcontainersConfiguration.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "payment-mock.webhook-secret=" + PaymentMockTest.SECRET,
        "payment-mock.delay-min=PT0.1S", "payment-mock.delay-max=PT0.15S", // > 0: create must answer PENDING
        "payment-mock.failure-rate=0", "payment-mock.duplicate-rate=0",
        "payment-mock.max-attempts=4", "payment-mock.backoff-base=PT0.02S"})
class PaymentMockTest {

    static final String SECRET = "test-only-secret";
    static final WebhookReceiver RECEIVER = newReceiver();
    private static final Pattern SIG = Pattern.compile("t=(\\d+),v1=([0-9a-f]{64})");

    @LocalServerPort int port;
    RestClient http;

    @DynamicPropertySource
    static void webhookUrl(DynamicPropertyRegistry r) {
        r.add("payment-mock.webhook-url", () -> RECEIVER.url().toString());
    }

    @BeforeEach
    void setUp() {
        http = RestClient.create("http://localhost:" + port);
        RECEIVER.reset();
    }

    @AfterAll
    static void stop() {
        RECEIVER.close();
    }

    @Test
    @DisplayName("create → 201 PENDING; then one signed payment.succeeded webhook; status SUCCEEDED")
    void successfulPaymentSendsOneSignedWebhook() {
        String order = order();
        Resp created = create(order, 49_900);
        assertThat(created.status()).isEqualTo(201);
        assertThat(created.body()).contains("\"status\":\"PENDING\"").contains("\"orderId\":\"" + order + "\"");
        String paymentId = field(created.body(), "paymentId");

        await(() -> RECEIVER.deliveriesFor(order).size() == 1);
        WebhookReceiver.Delivery d = RECEIVER.deliveriesFor(order).getFirst();
        assertThat(d.body()).matches("\\{\"eventId\":\"evt_[0-9a-f-]{36}\",\"type\":\"payment.succeeded\","
                + "\"paymentId\":\"" + paymentId + "\",\"orderId\":\"" + order + "\",\"amount\":49900}");
        assertSignatureValid(d);
        assertThat(get("/internal/payments/" + paymentId).body()).contains("\"status\":\"SUCCEEDED\"");
        assertThat(get("/internal/payments/by-order/" + order).body()).contains(paymentId);
    }

    @Test
    @DisplayName("same order twice → same payment (200), one webhook: no double charge; other amount → 422")
    void createIsIdempotentOnTheOrderId() {
        String order = order();
        Resp first = create(order, 100);
        Resp retry = create(order, 100);

        assertThat(retry.status()).isEqualTo(200);
        assertThat(field(retry.body(), "paymentId")).isEqualTo(field(first.body(), "paymentId"));
        assertThat(create(order, 999).status()).isEqualTo(422);
        await(() -> RECEIVER.deliveriesFor(order).size() == 1);
        sleep(200);
        assertThat(RECEIVER.deliveriesFor(order)).as("still one webhook").hasSize(1);
    }

    @Test
    @DisplayName("receiver answers 500, 500, then 200 → 3 attempts of the same event, then stops")
    void retriesUntilA2xx() {
        RECEIVER.script(500, 500);
        String order = order();
        create(order, 100);

        await(() -> RECEIVER.deliveriesFor(order).size() == 3);
        sleep(300);
        List<WebhookReceiver.Delivery> ds = RECEIVER.deliveriesFor(order);
        assertThat(ds).hasSize(3);
        assertThat(ds).extracting(WebhookReceiver.Delivery::body).containsOnly(ds.getFirst().body());
        ds.forEach(this::assertSignatureValid);
    }

    @Test
    @DisplayName("receiver always fails → gives up after max-attempts (4); status stays SUCCEEDED for reconciliation")
    void givesUpAfterMaxAttempts() {
        RECEIVER.answerAlways(503);
        String order = order();
        String paymentId = field(create(order, 100).body(), "paymentId");

        await(() -> RECEIVER.deliveriesFor(order).size() == 4);
        sleep(600); // longer than the next backoff would be (0.02 s × 2^4 + jitter)
        assertThat(RECEIVER.deliveriesFor(order)).hasSize(4);
        assertThat(get("/internal/payments/" + paymentId).body()).contains("\"status\":\"SUCCEEDED\"");
    }

    @Test
    @DisplayName("refund: SUCCEEDED → REFUNDED (200), again 200; unknown payment 404")
    void refundIsIdempotent() {
        String order = order();
        String paymentId = field(create(order, 100).body(), "paymentId");
        await(() -> get("/internal/payments/" + paymentId).body().contains("SUCCEEDED"));

        assertThat(post("/internal/payments/" + paymentId + "/refund").status()).isEqualTo(200);
        Resp again = post("/internal/payments/" + paymentId + "/refund");
        assertThat(again.status()).isEqualTo(200);
        assertThat(again.body()).contains("\"status\":\"REFUNDED\"");
        assertThat(post("/internal/payments/pay_nope/refund").status()).isEqualTo(404);
    }

    @Test
    @DisplayName("cancel after the outcome → 409 with SUCCEEDED (the outcome won; checkout must treat it as paid)")
    void cancelAfterOutcomeIsAConflict() {
        String order = order();
        String paymentId = field(create(order, 100).body(), "paymentId");
        await(() -> get("/internal/payments/" + paymentId).body().contains("SUCCEEDED"));

        Resp cancel = post("/internal/payments/" + paymentId + "/cancel");
        assertThat(cancel.status()).isEqualTo(409);
        assertThat(cancel.body()).contains("\"status\":\"SUCCEEDED\"");
    }

    @Test
    @DisplayName("invalid create: bad order id characters or non-positive amount → 400")
    void validatesInput() {
        assertThat(create("bad\"id", 100).status()).isEqualTo(400);
        assertThat(create(order(), 0).status()).isEqualTo(400);
    }

    // --- helpers -------------------------------------------------------------------------

    /** What checkout will do: recompute the HMAC over "<t>." + raw body and compare. */
    private void assertSignatureValid(WebhookReceiver.Delivery d) {
        Matcher m = SIG.matcher(d.signature());
        assertThat(m.matches()).as("X-Signature format: %s", d.signature()).isTrue();
        long t = Long.parseLong(m.group(1));
        assertThat(Math.abs(t - System.currentTimeMillis() / 1000)).as("t is now, in seconds").isLessThan(10);
        assertThat(m.group(2)).isEqualTo(new WebhookSigner(SECRET).hexHmac(t, d.body().getBytes(StandardCharsets.UTF_8)));
    }

    record Resp(int status, String body) {}

    private Resp create(String orderId, long amount) {
        return send(http.post().uri("/internal/payments").contentType(MediaType.APPLICATION_JSON)
                .body("{\"orderId\":\"%s\",\"amount\":%d}".formatted(orderId.replace("\"", "\\\""), amount)));
    }

    private Resp get(String path) {
        return send(http.get().uri(path));
    }

    private Resp post(String path) {
        return send(http.post().uri(path));
    }

    private static Resp send(RestClient.RequestHeadersSpec<?> spec) {
        return spec.exchange((req, res) -> new Resp(res.getStatusCode().value(),
                new String(res.getBody().readAllBytes(), StandardCharsets.UTF_8)));
    }

    static String field(String json, String name) {
        Matcher m = Pattern.compile("\"" + name + "\":\"([^\"]+)\"").matcher(json);
        assertThat(m.find()).as("%s in %s", name, json).isTrue();
        return m.group(1);
    }

    static String order() {
        return UUID.randomUUID().toString();
    }

    static void await(BooleanSupplier condition) {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (!condition.getAsBoolean()) {
            assertThat(System.nanoTime()).as("condition not met within 10 s").isLessThan(deadline);
            sleep(20);
        }
    }

    static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    static WebhookReceiver newReceiver() {
        try {
            return new WebhookReceiver();
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
