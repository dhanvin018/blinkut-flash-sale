package com.blinkut.paymentmock.payment;

import static com.blinkut.paymentmock.payment.PaymentMockTest.await;
import static com.blinkut.paymentmock.payment.PaymentMockTest.field;
import static com.blinkut.paymentmock.payment.PaymentMockTest.order;
import static com.blinkut.paymentmock.payment.PaymentMockTest.sleep;
import static org.assertj.core.api.Assertions.assertThat;

import com.blinkut.paymentmock.TestcontainersConfiguration;
import java.nio.charset.StandardCharsets;
import java.util.List;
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

/** Every payment fails and every webhook is sent twice; outcomes come after 3 s so a cancel can win, even on a busy PC. */
@Import(TestcontainersConfiguration.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "payment-mock.webhook-secret=test-only-secret",
        "payment-mock.delay-min=PT3S", "payment-mock.delay-max=PT3S",
        "payment-mock.failure-rate=1", "payment-mock.duplicate-rate=1",
        "payment-mock.backoff-base=PT0.02S"})
class PaymentMockFailureTest {

    static final WebhookReceiver RECEIVER = PaymentMockTest.newReceiver();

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
        get("/internal/payments/pay_warmup"); // the first request is slow (cold JVM): spend that before the clock starts
    }

    @AfterAll
    static void stop() {
        RECEIVER.close();
    }

    @Test
    @DisplayName("failed payment → payment.failed webhook delivered twice with the same eventId (checkout must dedupe)")
    void failedPaymentWebhookIsDuplicated() {
        String order = order();
        String paymentId = field(create(order), "paymentId");

        await(() -> RECEIVER.deliveriesFor(order).size() == 2);
        List<WebhookReceiver.Delivery> ds = RECEIVER.deliveriesFor(order);
        assertThat(ds.get(0).body()).contains("\"type\":\"payment.failed\"").isEqualTo(ds.get(1).body());
        assertThat(field(ds.get(0).body(), "eventId")).isEqualTo(field(ds.get(1).body(), "eventId"));
        assertThat(get("/internal/payments/" + paymentId)).contains("\"status\":\"FAILED\"");
        assertThat(post("/internal/payments/" + paymentId + "/refund")).as("never succeeded").isEqualTo(409);
    }

    @Test
    @DisplayName("cancel before the outcome → CANCELLED (200, again 200), and no webhook is ever sent")
    void cancelBeforeOutcomeSuppressesTheWebhook() {
        String order = order();
        String paymentId = field(create(order), "paymentId");

        assertThat(post("/internal/payments/" + paymentId + "/cancel")).isEqualTo(200);
        assertThat(post("/internal/payments/" + paymentId + "/cancel")).as("idempotent").isEqualTo(200);
        sleep(3_500);
        assertThat(RECEIVER.deliveriesFor(order)).isEmpty();
        assertThat(get("/internal/payments/" + paymentId)).contains("\"status\":\"CANCELLED\"");
    }

    private String create(String orderId) {
        return http.post().uri("/internal/payments").contentType(MediaType.APPLICATION_JSON)
                .body("{\"orderId\":\"%s\",\"amount\":100}".formatted(orderId))
                .exchange((req, res) -> new String(res.getBody().readAllBytes(), StandardCharsets.UTF_8));
    }

    private String get(String path) {
        return http.get().uri(path)
                .exchange((req, res) -> new String(res.getBody().readAllBytes(), StandardCharsets.UTF_8));
    }

    private int post(String path) {
        return http.post().uri(path).exchange((req, res) -> res.getStatusCode().value());
    }
}
