package com.blinkut.checkout;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.client.RestClient;

/** POST /api/checkout + GET /api/orders/:id over HTTP, real Postgres, fake inventory and provider. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"checkout.webhook.secret=test-only-secret", "checkout.unit-price=100",
                "checkout.saga.jobs.enabled=false"}) // API only: the payment-create retry job would add creates
@Import(TestcontainersConfiguration.class)
class CheckoutApiTest {

    static final FakeUpstreams UP = new FakeUpstreams();
    private static final Pattern ID = Pattern.compile("\"id\":\"([0-9a-f-]{36})\"");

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
    RestClient http;
    /** Fresh users per test: tests share one database, and keys are per user. */
    String alice;
    String bob;

    @BeforeEach
    void setUp() {
        http = RestClient.create("http://localhost:" + port);
        alice = "alice-" + UUID.randomUUID();
        bob = "bob-" + UUID.randomUUID();
        UP.reset();
    }

    record Resp(int status, String body) {}

    @Test
    @DisplayName("new checkout → 201 PAYMENT_PENDING, amount = qty × price, payment created, OrderCreated in the outbox")
    void createsAnOrder() {
        UUID r = UP.reservation(alice, 2, "HELD", true);

        Resp resp = checkout(alice, "k1", r);

        assertThat(resp.status()).isEqualTo(201);
        assertThat(resp.body()).contains("\"status\":\"PAYMENT_PENDING\"", "\"reservation_id\":\"" + r + "\"",
                "\"amount\":200", "\"qty\":2");
        String orderId = id(resp);
        assertThat(UP.paymentCreates).singleElement().asString().contains(orderId, "200");
        assertThat(jdbc.sql("SELECT payment_id FROM orders WHERE id = CAST(:id AS uuid)").param("id", orderId)
                .query(String.class).single()).startsWith("pay_");
        assertThat(jdbc.sql("SELECT count(*) FROM outbox WHERE msg_key = :k AND event_type = 'OrderCreated'")
                .param("k", orderId).query(Integer.class).single()).isEqualTo(1);
    }

    @Test
    @DisplayName("retry with the same key → the stored reply, byte for byte; no second order or payment")
    void sameKeyReplays() {
        UUID r = UP.reservation(alice, 1, "HELD", true);
        Resp first = checkout(alice, "k1", r);
        Resp retry = checkout(alice, "k1", r);

        assertThat(retry).isEqualTo(first);
        assertThat(orderCount(r)).isEqualTo(1);
        assertThat(UP.paymentCreates).hasSize(1);
        assertThat(UP.reservationLookups).as("the replay doesn't even ask inventory").hasSize(1);
    }

    @Test
    @DisplayName("same key, different reservation → 422; same key for another user is independent")
    void keyReuseForAnotherRequestIs422() {
        UUID r1 = UP.reservation(alice, 1, "HELD", true);
        UUID r2 = UP.reservation(alice, 1, "HELD", true);
        UUID b = UP.reservation(bob, 1, "HELD", true);
        checkout(alice, "k1", r1);

        assertThat(checkout(alice, "k1", r2).status()).isEqualTo(422);
        assertThat(checkout(bob, "k1", b).status()).as("keys are per user").isEqualTo(201);
    }

    @Test
    @DisplayName("same reservation, another key → 200 with the same order (one order per reservation)")
    void oneOrderPerReservation() {
        UUID r = UP.reservation(alice, 1, "HELD", true);
        Resp first = checkout(alice, "k1", r);
        Resp second = checkout(alice, "k2", r);

        assertThat(second.status()).isEqualTo(200);
        assertThat(id(second)).isEqualTo(id(first));
        assertThat(orderCount(r)).isEqualTo(1);
    }

    @Test
    @DisplayName("someone else's or unknown reservation → 404; expired or released → 409; nothing stored")
    void rejectsReservationsThatAreNotYoursOrNotLive() {
        UUID bobs = UP.reservation(bob, 1, "HELD", true);
        UUID expired = UP.reservation(alice, 1, "HELD", false);
        UUID released = UP.reservation(alice, 1, "RELEASED", false);

        assertThat(checkout(alice, "k1", bobs).status()).isEqualTo(404);
        assertThat(checkout(alice, "k2", UUID.randomUUID()).status()).isEqualTo(404);
        assertThat(checkout(alice, "k3", expired).body()).contains("reservation_not_held");
        assertThat(checkout(alice, "k4", released).status()).isEqualTo(409);
        assertThat(jdbc.sql("SELECT count(*) FROM orders WHERE user_id = :u AND reservation_id IN (:a, :b, :c)")
                .param("u", alice).param("a", bobs).param("b", expired).param("c", released).query(Integer.class).single()).isZero();
    }

    @Test
    @DisplayName("inventory down → 503 and the key is released, so the retry succeeds once inventory is back")
    void transientFailureReleasesTheKey() {
        UUID r = UP.reservation(alice, 1, "HELD", true);
        UP.inventoryDown = true;
        assertThat(checkout(alice, "k1", r).status()).isEqualTo(503);

        UP.inventoryDown = false;
        assertThat(checkout(alice, "k1", r).status()).isEqualTo(201);
    }

    @Test
    @DisplayName("provider down → the order is still created (201, PAYMENT_PENDING, no payment id) for the saga to reconcile")
    void providerDownStillCreatesTheOrder() {
        UUID r = UP.reservation(alice, 1, "HELD", true);
        UP.paymentsDown = true;

        Resp resp = checkout(alice, "k1", r);

        assertThat(resp.status()).isEqualTo(201);
        assertThat(jdbc.sql("SELECT payment_id FROM orders WHERE id = CAST(:id AS uuid)").param("id", id(resp))
                .query(String.class).optional()).isEmpty();
    }

    @Test
    @DisplayName("20 concurrent requests, same key → 1 order; every 2xx reply is the same order, the rest 409")
    void concurrentSameKeyCreatesOneOrder() throws Exception {
        UUID r = UP.reservation(alice, 1, "HELD", true);
        List<Resp> results = concurrently(20, () -> checkout(alice, "k1", r));

        assertThat(orderCount(r)).isEqualTo(1);
        assertThat(results).allSatisfy(x -> assertThat(x.status()).isIn(200, 201, 409));
        assertThat(results.stream().filter(x -> x.status() < 300).map(CheckoutApiTest::id).distinct()).hasSize(1);
        assertThat(UP.paymentCreates).hasSize(1);
    }

    @Test
    @DisplayName("20 concurrent requests, same reservation, 20 different keys → still 1 order")
    void concurrentDifferentKeysCreateOneOrder() throws Exception {
        UUID r = UP.reservation(alice, 1, "HELD", true);
        int[] n = {0};
        List<Resp> results = concurrently(20, () -> {
            String key;
            synchronized (n) {
                key = "key-" + n[0]++;
            }
            return checkout(alice, key, r);
        });

        assertThat(orderCount(r)).isEqualTo(1);
        assertThat(results.stream().map(CheckoutApiTest::id).distinct()).hasSize(1);
        assertThat(results).filteredOn(x -> x.status() == 201).hasSize(1);
    }

    @Test
    @DisplayName("missing Idempotency-Key or reservation_id → 400")
    void validatesInput() {
        UUID r = UP.reservation(alice, 1, "HELD", true);
        assertThat(checkout(alice, null, r).status()).isEqualTo(400);
        int noBody = http.post().uri("/api/checkout").header("X-User-Id", alice).header("Idempotency-Key", "k")
                .contentType(MediaType.APPLICATION_JSON).body("{}").exchange((q, s) -> s.getStatusCode().value());
        assertThat(noBody).isEqualTo(400);
    }

    @Test
    @DisplayName("GET /api/orders/:id: the owner gets it; another user, an unknown id or garbage → 404")
    void getOrderIsOwnerScoped() {
        UUID r = UP.reservation(alice, 1, "HELD", true);
        String orderId = id(checkout(alice, "k1", r));

        Resp mine = get(alice, orderId);
        assertThat(mine.status()).isEqualTo(200);
        assertThat(mine.body()).contains("\"id\":\"" + orderId + "\"", "\"status\":\"PAYMENT_PENDING\"");
        assertThat(get(bob, orderId).status()).isEqualTo(404);
        assertThat(get(alice, UUID.randomUUID().toString()).status()).isEqualTo(404);
        assertThat(get(alice, "not-a-uuid").status()).isEqualTo(404);
    }

    // --- helpers -------------------------------------------------------------------------

    private Resp checkout(String user, String key, UUID reservation) {
        return http.post().uri("/api/checkout")
                .headers(h -> {
                    h.set("X-User-Id", user);
                    if (key != null) h.set("Idempotency-Key", key);
                })
                .contentType(MediaType.APPLICATION_JSON)
                .body("{\"reservation_id\":\"" + reservation + "\"}")
                .exchange((q, s) -> new Resp(s.getStatusCode().value(),
                        new String(s.getBody().readAllBytes(), StandardCharsets.UTF_8)));
    }

    private Resp get(String user, String orderId) {
        return http.get().uri("/api/orders/" + orderId).header("X-User-Id", user)
                .exchange((q, s) -> new Resp(s.getStatusCode().value(),
                        new String(s.getBody().readAllBytes(), StandardCharsets.UTF_8)));
    }

    private int orderCount(UUID reservation) {
        return jdbc.sql("SELECT count(*) FROM orders WHERE reservation_id = :r").param("r", reservation)
                .query(Integer.class).single();
    }

    static String id(Resp r) {
        Matcher m = ID.matcher(r.body());
        assertThat(m.find()).as("order id in %s", r.body()).isTrue();
        return m.group(1);
    }

    private static List<Resp> concurrently(int n, java.util.concurrent.Callable<Resp> task) throws Exception {
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Resp>> fs = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(n)) {
            for (int i = 0; i < n; i++) {
                fs.add(pool.submit(() -> {
                    go.await();
                    return task.call();
                }));
            }
            go.countDown();
            List<Resp> out = new ArrayList<>();
            for (Future<Resp> f : fs) {
                out.add(f.get(30, TimeUnit.SECONDS));
            }
            return out;
        }
    }
}
