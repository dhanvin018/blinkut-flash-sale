package com.blinkut.inventory.nearest;

import static org.assertj.core.api.Assertions.assertThat;

import com.blinkut.inventory.TestcontainersConfiguration;
import com.blinkut.inventory.reservation.ReservationService;
import com.blinkut.inventory.reservation.ReserveResult;
import com.blinkut.inventory.reservation.StockAdmin;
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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;

/**
 * ADR 0006 as executable specification. The customer stands at (12.90, 77.60); 0.01 degree of latitude is
 * about 1.11 km, so near = 1.11 km, mid = 3.34 km, far = 5.56 km. Each test has its own product.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "eval.hooks.enabled=true")
@Import(TestcontainersConfiguration.class)
class NearestStoreTest {

    @LocalServerPort int port;
    @Autowired ReservationService reservations;
    @Autowired StockAdmin stockAdmin;
    @Autowired JdbcClient jdbc;
    @Autowired PlatformTransactionManager txManager;

    RestClient http;
    String product;
    String near;
    String mid;
    String far;

    record Resp(int status, String body, String retryAfter) {
        String field(String name) {
            Matcher m = Pattern.compile("\"" + name + "\":\"?([^\",}]+)").matcher(body);
            assertThat(m.find()).as("%s in %s", name, body).isTrue();
            return m.group(1);
        }
    }

    @BeforeEach
    void setUp() {
        http = RestClient.builder().baseUrl("http://localhost:" + port)
                .requestFactory(new JdkClientHttpRequestFactory()).build();
        String run = UUID.randomUUID().toString();
        product = "p-" + run;
        near = "near-" + run;
        mid = "mid-" + run;
        far = "far-" + run;
        assertThat(post("/internal/eval/stores", null, """
                {"stores":[{"store_id":"%s","lat":12.95,"lng":77.60},
                           {"store_id":"%s","lat":12.91,"lng":77.60},
                           {"store_id":"%s","lat":12.93,"lng":77.60}]}""".formatted(far, near, mid)).status())
                .isEqualTo(204);
    }

    @Test
    @DisplayName("nearest store with enough stock wins; sold-out and too-small stores are skipped")
    void picksTheNearestStoreWithEnoughStock() {
        seed(near, 1);
        seed(mid, 2);
        seed(far, 9);

        Resp alice = nearest("alice", 1);
        assertThat(alice.status()).isEqualTo(201);
        assertThat(alice.field("store_id")).isEqualTo(near);
        assertThat(Double.parseDouble(alice.field("distance_km"))).isBetween(1.10, 1.13);

        assertThat(nearest("bob", 1).field("store_id")).as("near is empty now").isEqualTo(mid);
        assertThat(nearest("carol", 2).field("store_id")).as("mid has only 1 left").isEqualTo(far);
    }

    @Test
    @DisplayName("a retry returns the same hold, even if a nearer store has stock again")
    void retryKeepsTheSameHold() {
        seed(near, 0);
        seed(far, 1);
        Resp first = nearest("alice", 1);
        assertThat(first.field("store_id")).isEqualTo(far);

        seed(near, 5);
        Resp retry = nearest("alice", 1);

        assertThat(retry.status()).isEqualTo(200);
        assertThat(retry.field("reservation_id")).isEqualTo(first.field("reservation_id"));
        assertThat(retry.field("store_id")).isEqualTo(far);
        assertThat(available(near)).isEqualTo(5);
    }

    @Test
    @DisplayName("race: a retry at another store waits for the uncommitted first hold and returns it")
    void concurrentRetryAtAnotherStoreCannotTakeASecondUnit() throws Exception {
        seed(near, 1);
        seed(far, 1);
        CountDownLatch retryStarted = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newSingleThreadExecutor()) {
            Future<ReserveResult>[] retry = new Future[1];
            // A holds a unit at far, uncommitted, while its retry B goes for near.
            ReserveResult a = new TransactionTemplate(txManager).execute(status -> {
                ReserveResult r = reservations.reserveForNearest("alice", far, product, 1);
                retry[0] = pool.submit(() -> {
                    retryStarted.countDown();
                    return reservations.reserveForNearest("alice", near, product, 1);
                });
                awaitBlockedOnMe(retryStarted);
                return r;
            });
            ReserveResult b = retry[0].get(30, TimeUnit.SECONDS);

            assertThat(((ReserveResult.Reserved) b).existing()).isTrue();
            assertThat(((ReserveResult.Reserved) b).reservationId())
                    .isEqualTo(((ReserveResult.Reserved) a).reservationId());
            assertThat(available(near)).as("the retry took nothing").isEqualTo(1);
        }
    }

    @Test
    @DisplayName("60 users, 3 stores x 2 units: exactly 6 holds, nothing left, nothing oversold")
    void crowdSellsEveryUnitOnceAcrossStores() throws Exception {
        seed(near, 2);
        seed(mid, 2);
        seed(far, 2);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Resp>> futures = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(60)) {
            for (int i = 0; i < 60; i++) {
                String user = "user-" + i;
                futures.add(pool.submit(() -> {
                    go.await();
                    Resp r = nearest(user, 1);
                    for (int retry = 0; r.status() == 429 && retry < 10; retry++) {
                        Thread.sleep(200);
                        r = nearest(user, 1);
                    }
                    return r;
                }));
            }
            go.countDown();
            List<Integer> statuses = new ArrayList<>();
            for (Future<Resp> f : futures) {
                statuses.add(f.get(60, TimeUnit.SECONDS).status());
            }
            assertThat(statuses).filteredOn(s -> s == 201).hasSize(6);
            assertThat(statuses).filteredOn(s -> s == 409).hasSize(54);
        }
        assertThat(available(near) + available(mid) + available(far)).isZero();
        assertThat(jdbc.sql("SELECT sum(qty) FROM reservation WHERE product_id = :p AND status = 'HELD'")
                .param("p", product).query(Integer.class).single()).isEqualTo(6);
    }

    @Test
    @DisplayName("a store beyond 10 km is never picked: 409")
    void outOfRangeIsSoldOut() {
        seed(near, 5);
        Resp resp = post("/api/cart/reserve-nearest", "alice", body(1, 13.50, 77.60));
        assertThat(resp.status()).isEqualTo(409);
        assertThat(available(near)).isEqualTo(5);
    }

    @Test
    @DisplayName("graded contract: plain reserve still 409s for its store even if a neighbour has stock")
    void plainReserveDoesNotFallBack() {
        seed(near, 0);
        seed(mid, 5);
        assertThat(post("/api/cart/reserve", "alice",
                "{\"store_id\":\"%s\",\"product_id\":\"%s\",\"qty\":1}".formatted(near, product)).status())
                .isEqualTo(409);
        assertThat(available(mid)).isEqualTo(5);
    }

    @Test
    void invalidInputIs400() {
        assertThat(post("/api/cart/reserve-nearest", "alice", body(0, 12.9, 77.6)).status()).isEqualTo(400);
        assertThat(post("/api/cart/reserve-nearest", "alice", body(1, 91, 77.6)).status()).isEqualTo(400);
        assertThat(post("/api/cart/reserve-nearest", "alice",
                "{\"product_id\":\"p\",\"qty\":1}").status()).as("no location").isEqualTo(400);
        assertThat(post("/api/cart/reserve-nearest", null, body(1, 12.9, 77.6)).status()).isEqualTo(400);
        assertThat(post("/internal/eval/stores", null, "{\"stores\":[]}").status()).isEqualTo(400);
    }

    // --- helpers -------------------------------------------------------------------------

    /**
     * Returns once another backend waits for this transaction to finish (pg_locks), so the interleaving is
     * forced, not guessed. Without the unique index nothing ever waits, and this fails.
     */
    private void awaitBlockedOnMe(CountDownLatch started) {
        try {
            assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();
            for (int i = 0; i < 200; i++) {
                boolean blocked = jdbc.sql("""
                        SELECT EXISTS (SELECT 1 FROM pg_stat_activity
                                        WHERE pg_backend_pid() = ANY (pg_blocking_pids(pid)))
                        """).query(Boolean.class).single();
                if (blocked) {
                    return;
                }
                Thread.sleep(25);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        throw new AssertionError("the retry never waited for the first hold");
    }

    private void seed(String store, int stock) {
        stockAdmin.seed(store, product, stock);
    }

    private Resp nearest(String user, int qty) {
        return post("/api/cart/reserve-nearest", user, body(qty, 12.90, 77.60));
    }

    private String body(int qty, double lat, double lng) {
        return "{\"product_id\":\"%s\",\"qty\":%d,\"lat\":%s,\"lng\":%s}".formatted(product, qty, lat, lng);
    }

    private Resp post(String path, String user, String json) {
        return http.post().uri(path)
                .headers(h -> { if (user != null) h.set("X-User-Id", user); })
                .contentType(MediaType.APPLICATION_JSON).body(json)
                .exchange((req, res) -> new Resp(res.getStatusCode().value(),
                        new String(res.getBody().readAllBytes(), StandardCharsets.UTF_8),
                        res.getHeaders().getFirst("Retry-After")));
    }

    private int available(String store) {
        return jdbc.sql("SELECT available FROM stock WHERE store_id = :s AND product_id = :p")
                .param("s", store).param("p", product).query(Integer.class).single();
    }
}
