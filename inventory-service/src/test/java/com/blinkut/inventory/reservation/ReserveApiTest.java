package com.blinkut.inventory.reservation;

import static org.assertj.core.api.Assertions.assertThat;

import com.blinkut.inventory.TestcontainersConfiguration;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.client.RestClient;

/** The HTTP contract of {@code POST /api/cart/reserve} and the internal eval seed, over a real server + Postgres. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "eval.hooks.enabled=true")
@Import(TestcontainersConfiguration.class)
class ReserveApiTest {

    private static final Pattern RESERVATION_ID = Pattern.compile("\"reservation_id\"\\s*:\\s*\"([0-9a-f-]{36})\"");

    @LocalServerPort int port;
    @Autowired JdbcClient jdbc;

    RestClient http;
    String store;

    record Resp(int status, String body) {}

    @BeforeEach
    void setUp() {
        http = RestClient.create("http://localhost:" + port);
        store = "store-" + UUID.randomUUID();
    }

    @Test
    void reserveReturns201ThenRetry200ThenOtherUser409() {
        assertThat(seed(store, "p1", 1).status()).isEqualTo(204);

        Resp first = reserve("alice", body(store, "p1", 1));
        assertThat(first.status()).isEqualTo(201);
        String id = reservationId(first);

        Resp retry = reserve("alice", body(store, "p1", 1));
        assertThat(retry.status()).isEqualTo(200);
        assertThat(reservationId(retry)).isEqualTo(id);

        Resp other = reserve("bob", body(store, "p1", 1));
        assertThat(other.status()).isEqualTo(409);
        assertThat(other.body()).contains("sold_out");
    }

    @Test
    void invalidInputIs400() {
        seed(store, "p1", 5);
        assertThat(reserve("alice", body(store, "p1", 0)).status()).isEqualTo(400);
        assertThat(reserve("alice", body(store, "p1", ReserveController.MAX_QTY + 1)).status()).isEqualTo(400);
        assertThat(reserve("alice", body("", "p1", 1)).status()).isEqualTo(400);
        assertThat(reserve("alice", "not json").status()).isEqualTo(400);
        assertThat(reserve(null, body(store, "p1", 1)).status()).isEqualTo(400);
        assertThat(available(store, "p1")).isEqualTo(5);
    }

    @Test
    void reseedCancelsOldHoldsWithoutReturningTheirStock() {
        seed(store, "p1", 2);
        reserve("alice", body(store, "p1", 2));

        seed(store, "p1", 3);

        assertThat(available(store, "p1")).isEqualTo(3);
        assertThat(jdbc.sql("SELECT count(*) FROM reservation WHERE store_id = :s AND status = 'HELD'")
                .param("s", store).query(Integer.class).single()).isZero();
    }

    // --- helpers -------------------------------------------------------------------------

    @Test
    void afterSellOutTheFastPathStill409sOthersAndGivesHoldersTheirHoldBack() {
        seed(store, "p1", 1);
        Resp alice = reserve("alice", body(store, "p1", 1));
        assertThat(alice.status()).isEqualTo(201);
        assertThat(reserve("bob", body(store, "p1", 1)).status()).as("sets the sold-out flag").isEqualTo(409);

        assertThat(reserve("carol", body(store, "p1", 1)).status()).as("fast path, no database").isEqualTo(409);
        Resp retry = reserve("alice", body(store, "p1", 1));
        assertThat(retry.status()).as("a holder's retry is still idempotent").isEqualTo(200);
        assertThat(reservationId(retry)).isEqualTo(reservationId(alice));

        // Stock comes back (re-seed) → flag cleared after commit → the next reserve gets a unit.
        seed(store, "p1", 1);
        assertThat(reserve("dave", body(store, "p1", 1)).status()).isEqualTo(201);
    }

    @Test
    void askingForTooManyDoesNotBlockSomeoneWhoWantsOne() {
        seed(store, "p1", 3);
        assertThat(reserve("bulk", body(store, "p1", 5)).status()).isEqualTo(409);

        assertThat(reserve("alice", body(store, "p1", 1)).status()).as("3 units are still there (O25)").isEqualTo(201);
        assertThat(available(store, "p1")).isEqualTo(2);
    }

    private Resp reserve(String userId, String json) {
        return http.post().uri("/api/cart/reserve")
                .headers(h -> { if (userId != null) h.set("X-User-Id", userId); })
                .contentType(MediaType.APPLICATION_JSON).body(json)
                .exchange((req, res) -> new Resp(res.getStatusCode().value(),
                        new String(res.getBody().readAllBytes(), StandardCharsets.UTF_8)));
    }

    @Test
    void internalReservationLookupShowsOwnerAndLiveness() {
        seed(store, "p1", 1);
        String id = reservationId(reserve("alice", body(store, "p1", 1)));

        Resp found = http.get().uri("/internal/reservations/" + id)
                .exchange((req, res) -> new Resp(res.getStatusCode().value(),
                        new String(res.getBody().readAllBytes(), StandardCharsets.UTF_8)));
        assertThat(found.status()).isEqualTo(200);
        assertThat(found.body()).contains("\"user_id\":\"alice\"", "\"status\":\"HELD\"", "\"live\":true", "\"qty\":1");

        int missing = http.get().uri("/internal/reservations/" + UUID.randomUUID())
                .exchange((req, res) -> res.getStatusCode().value());
        assertThat(missing).isEqualTo(404);
    }

    private Resp seed(String storeId, String productId, int stock) {
        return http.post().uri("/internal/eval/seed")
                .contentType(MediaType.APPLICATION_JSON)
                .body("{\"store_id\":\"%s\",\"product_id\":\"%s\",\"stock\":%d}".formatted(storeId, productId, stock))
                .exchange((req, res) -> new Resp(res.getStatusCode().value(), ""));
    }

    private static String body(String storeId, String productId, int qty) {
        return "{\"store_id\":\"%s\",\"product_id\":\"%s\",\"qty\":%d}".formatted(storeId, productId, qty);
    }

    private static String reservationId(Resp resp) {
        Matcher m = RESERVATION_ID.matcher(resp.body());
        assertThat(m.find()).as("reservation_id in %s", resp.body()).isTrue();
        return m.group(1);
    }

    private int available(String storeId, String productId) {
        return jdbc.sql("SELECT available FROM stock WHERE store_id = :s AND product_id = :p")
                .param("s", storeId).param("p", productId).query(Integer.class).single();
    }
}
