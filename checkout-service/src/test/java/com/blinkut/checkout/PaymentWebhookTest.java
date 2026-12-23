package com.blinkut.checkout;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.client.RestClient;

/**
 * POST /api/payments/webhook over HTTP with real HMACs (computed here, independently of the code under
 * test). The secret is a test-only value, not the deployment's.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "checkout.webhook.secret=" + PaymentWebhookTest.SECRET)
@Import(TestcontainersConfiguration.class)
class PaymentWebhookTest {

    static final String SECRET = "test-only-secret";

    @LocalServerPort int port;
    @Autowired JdbcClient jdbc;
    RestClient http;
    UUID order;

    record Resp(int status, String body) {}

    @BeforeEach
    void setUp() {
        http = RestClient.create("http://localhost:" + port);
        order = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO orders (id, user_id, reservation_id, store_id, product_id, qty, amount, status)
                VALUES (:id, 'alice', :r, 's1', 'p1', 1, 100, 'PAYMENT_PENDING')
                """).param("id", order).param("r", UUID.randomUUID()).update();
    }

    @Test
    @DisplayName("our provider's camelCase webhook, correctly signed → 200, stored and applied once; the duplicate → 200 duplicate")
    void acceptsAndDeduplicates() {
        String body = ourBody("evt_" + UUID.randomUUID(), "payment.succeeded");

        Resp first = post(body, sign(now(), body));
        Resp again = post(body, sign(now(), body));

        assertThat(first).isEqualTo(new Resp(200, "{\"received\":true,\"duplicate\":false}"));
        assertThat(again).isEqualTo(new Resp(200, "{\"received\":true,\"duplicate\":true}"));
        assertThat(events()).containsExactly("SUCCEEDED");
        assertThat(jdbc.sql("SELECT processed_at IS NOT NULL FROM payment_events WHERE order_id = :o")
                .param("o", order).query(Boolean.class).single()).as("applied by the saga").isTrue();
        assertThat(jdbc.sql("SELECT status FROM orders WHERE id = :o").param("o", order).query(String.class).single())
                .isEqualTo("PAID");
        assertThat(jdbc.sql("SELECT count(*) FROM outbox WHERE event_type = 'OrderPaid' AND msg_key = :o")
                .param("o", order.toString()).query(Integer.class).single()).as("duplicate applied once").isEqualTo(1);
    }

    @Test
    @DisplayName("snake_case body from another sender → accepted")
    void acceptsSnakeCase() {
        String body = "{\"event_id\":\"e-" + UUID.randomUUID() + "\",\"order_id\":\"" + order + "\",\"status\":\"failed\"}";
        assertThat(post(body, sign(now(), body)).status()).isEqualTo(200);
        assertThat(events()).containsExactly("FAILED");
    }

    @Test
    @DisplayName("unsigned, wrong secret, tampered body, or stale t → 401 and nothing stored")
    void rejectsBadSignatures() {
        String body = ourBody("evt_" + UUID.randomUUID(), "payment.succeeded");
        long now = now();

        assertThat(post(body, null).status()).isEqualTo(401);
        assertThat(post(body, signWith("wrong-secret", now, body)).status()).isEqualTo(401);
        assertThat(post(body.replace("payment.succeeded", "payment.failed"), sign(now, body)).status()).isEqualTo(401);
        assertThat(post(body, sign(now - 400, body)).status()).as("replayed 400 s later").isEqualTo(401);
        assertThat(events()).isEmpty();
    }

    @Test
    @DisplayName("correctly signed, unknown order → 404 (DECISIONS #47); unreadable body → 400")
    void unknownOrderAndBadBody() {
        String unknown = "{\"eventId\":\"e1\",\"type\":\"payment.succeeded\",\"orderId\":\"" + UUID.randomUUID() + "\"}";
        assertThat(post(unknown, sign(now(), unknown)).status()).isEqualTo(404);
        String notUuid = "{\"eventId\":\"e2\",\"type\":\"payment.succeeded\",\"orderId\":\"order-42\"}";
        assertThat(post(notUuid, sign(now(), notUuid)).status()).isEqualTo(404);
        String garbage = "{\"hello\":\"world\"}";
        assertThat(post(garbage, sign(now(), garbage)).status()).isEqualTo(400);
    }

    @Test
    @DisplayName("the same event delivered 10× at once → stored exactly once")
    void concurrentDuplicatesStoreOnce() throws Exception {
        String body = ourBody("evt_" + UUID.randomUUID(), "payment.succeeded");
        String sig = sign(now(), body);
        CountDownLatch go = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(10)) {
            List<Callable<Resp>> tasks = java.util.Collections.nCopies(10, () -> {
                go.await();
                return post(body, sig);
            });
            List<Future<Resp>> fs = tasks.stream().map(pool::submit).toList();
            go.countDown();
            int fresh = 0;
            for (Future<Resp> f : fs) {
                Resp r = f.get(30, TimeUnit.SECONDS);
                assertThat(r.status()).isEqualTo(200);
                fresh += r.body().contains("\"duplicate\":false") ? 1 : 0;
            }
            assertThat(fresh).isEqualTo(1);
        }
        assertThat(events()).hasSize(1);
    }

    // --- helpers -------------------------------------------------------------------------

    private String ourBody(String eventId, String type) {
        return "{\"eventId\":\"" + eventId + "\",\"type\":\"" + type + "\",\"paymentId\":\"pay_1\",\"orderId\":\""
                + order + "\",\"amount\":100}";
    }

    private List<String> events() {
        return jdbc.sql("SELECT outcome FROM payment_events WHERE order_id = :o").param("o", order)
                .query(String.class).list();
    }

    private Resp post(String body, String signature) {
        return http.post().uri("/api/payments/webhook")
                .headers(h -> {
                    if (signature != null) h.set("X-Signature", signature);
                })
                .contentType(MediaType.APPLICATION_JSON)
                .body(body.getBytes(StandardCharsets.UTF_8))
                .exchange((q, s) -> new Resp(s.getStatusCode().value(),
                        new String(s.getBody().readAllBytes(), StandardCharsets.UTF_8)));
    }

    private static long now() {
        return System.currentTimeMillis() / 1000;
    }

    private static String sign(long t, String body) {
        return signWith(SECRET, t, body);
    }

    private static String signWith(String secret, long t, String body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] h = mac.doFinal((t + "." + body).getBytes(StandardCharsets.UTF_8));
            return "t=" + t + ",v1=" + HexFormat.of().formatHex(h);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
