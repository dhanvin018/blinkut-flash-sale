package com.blinkut.catalog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.KafkaTemplate;
import com.blinkut.catalog.stock.StockProjection;

/**
 * Spec for the catalog read model (M4): applied in seconds, idempotent by version, order-safe, and
 * rebuildable from the events alone (replay).
 */
@Import(TestcontainersConfiguration.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "catalog.cache.max-age=PT1M")
class StockReadModelTest {

    @Autowired KafkaTemplate<String, String> kafka;
    @Autowired StockProjection projection;
    @Autowired JdbcClient jdbc;
    @Autowired JsonMapper json;
    @LocalServerPort int port;

    private ResponseEntity<String> get(String store) {
        return RestClient.create("http://localhost:" + port).get()
                .uri("/api/stores/{s}/products", store)
                .retrieve().onStatus(st -> true, (q, r) -> {}).toEntity(String.class);
    }

    private JsonNode body(String store) {
        return json.readTree(get(store).getBody());
    }

    private static String event(String type, String store, String product, int available, long version) {
        return """
                {"event_id":"%s","event_type":"%s","event_version":1,"occurred_at":"%s",
                 "aggregate_id":"%s:%s","store_id":"%s","product_id":"%s","available":%d,"version":%d}
                """.formatted(UUID.randomUUID(), type, Instant.now(), store, product, store, product, available, version);
    }

    private void send(String store, String product, String json) {
        kafka.send("inventory.events", store + ":" + product, json);
    }

    private Integer available(String store, String product) {
        return jdbc.sql("SELECT available FROM product_stock WHERE store_id = :s AND product_id = :p")
                .param("s", store).param("p", product).query(Integer.class).optional().orElse(null);
    }

    @Test
    void stockEventsReachTheEndpointWithinSeconds() {
        String store = "s-" + UUID.randomUUID();
        send(store, "p1", event("StockSet", store, "p1", 10, 1));
        send(store, "p1", event("StockReserved", store, "p1", 9, 2));

        await().atMost(Duration.ofSeconds(10)).until(() -> Integer.valueOf(9).equals(available(store, "p1")));
        ResponseEntity<String> r = get(store);
        assertThat(r.getStatusCode().value()).isEqualTo(200);
        assertThat(r.getHeaders().getCacheControl()).contains("max-age=1");
        JsonNode b = json.readTree(r.getBody());
        assertThat(b.path("store_id").asString()).isEqualTo(store);
        assertThat(b.path("products").get(0).path("product_id").asString()).isEqualTo("p1");
        assertThat(b.path("products").get(0).path("available").asInt()).isEqualTo(9);
        assertThat(b.path("products").get(0).path("in_stock").asBoolean()).isTrue();
    }

    @Test
    void anOldOrRepeatedEventChangesNothing() {
        String store = "s-" + UUID.randomUUID();
        Instant t = Instant.now();
        assertThat(projection.apply(store, "p", 5, 3, t)).isTrue();
        assertThat(projection.apply(store, "p", 5, 3, t)).as("repeat").isFalse();
        assertThat(projection.apply(store, "p", 8, 2, t)).as("older").isFalse();
        assertThat(available(store, "p")).isEqualTo(5);
        assertThat(projection.apply(store, "p", 4, 4, t)).as("newer").isTrue();
        assertThat(available(store, "p")).isEqualTo(4);
    }

    @Test
    void replayInAnyOrderRebuildsTheSameState() {
        String store = "s-" + UUID.randomUUID();
        Instant t = Instant.now();
        // History: set 3, reserve → 2, reserve → 1, release → 2.
        int[][] history = {{3, 1}, {2, 2}, {1, 3}, {2, 4}};
        for (int[] h : history) projection.apply(store, "p", h[0], h[1], t);
        assertThat(available(store, "p")).isEqualTo(2);

        // Replay after a wipe, delivered shuffled and twice (at-least-once): same end state.
        jdbc.sql("DELETE FROM product_stock WHERE store_id = :s").param("s", store).update();
        int[] order = {3, 0, 2, 1, 3, 0};
        for (int i : order) projection.apply(store, "p", history[i][0], history[i][1], t);
        assertThat(available(store, "p")).isEqualTo(2);
    }

    @Test
    void cacheIsEvictedByTheNextEvent() {
        String store = "s-" + UUID.randomUUID();
        send(store, "p", event("StockSet", store, "p", 7, 1));
        await().atMost(Duration.ofSeconds(10)).until(() -> Integer.valueOf(7).equals(available(store, "p")));
        // Fill the cache (max age is 1 minute in this test, so only an eviction can refresh it).
        assertThat(body(store).path("products").get(0).path("available").asInt()).isEqualTo(7);

        send(store, "p", event("StockReserved", store, "p", 6, 2));
        await().atMost(Duration.ofSeconds(10)).until(
                () -> body(store).path("products").get(0).path("available").asInt() == 6);
    }

    @Test
    void malformedEventIsSkippedAndDoesNotBlockThePartition() {
        String store = "s-" + UUID.randomUUID();
        kafka.send("inventory.events", store + ":p", "{\"event_type\":\"StockSet\",\"store_id\":\"" + store + "\"}");
        kafka.send("inventory.events", store + ":p", "not json");
        send(store, "p", event("StockSet", store, "p", 4, 1));
        await().atMost(Duration.ofSeconds(15)).until(() -> Integer.valueOf(4).equals(available(store, "p")));
    }

    @Test
    void badStoreIdIsRejected() {
        assertThat(get("bad id!").getStatusCode().value()).isEqualTo(400);
    }
}
