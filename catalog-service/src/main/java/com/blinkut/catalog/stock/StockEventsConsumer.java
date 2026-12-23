package com.blinkut.catalog.stock;

import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.Set;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Keeps the read model in step with inventory (M4). Idempotent by version, not by a dedupe table: the
 * same event twice, an old event after a new one, or a full replay all end in the same rows
 * (DECISIONS #90). Ordering per product comes from the key {@code store:product} (one partition).
 */
@Component
class StockEventsConsumer {

    private static final Logger log = LoggerFactory.getLogger(StockEventsConsumer.class);
    static final Set<String> STOCK_EVENTS = Set.of("StockSet", "StockReserved", "StockReleased");

    private final StockProjection projection;
    private final StoreCatalogCache cache;
    private final JsonMapper json;
    private final MeterRegistry meters;

    StockEventsConsumer(StockProjection projection, StoreCatalogCache cache, JsonMapper json, MeterRegistry meters) {
        this.projection = projection;
        this.cache = cache;
        this.json = json;
        this.meters = meters;
    }

    @KafkaListener(topics = "inventory.events", groupId = "catalog-service")
    void onMessage(ConsumerRecord<String, String> record) {
        JsonNode event = json.readTree(record.value());
        String type = event.path("event_type").asString("");
        if (!STOCK_EVENTS.contains(type)) {
            return; // reservation outcomes are for checkout
        }
        String store = Events.text(event, "store_id");
        String product = Events.text(event, "product_id");
        int available = Events.integer(event, "available");
        long version = Events.longValue(event, "version");
        Instant occurredAt = Events.instant(event, "occurred_at");

        boolean applied = projection.apply(store, product, available, version, occurredAt);
        if (applied) {
            cache.evict(store);
            // Freshness (M4: "read model updated within seconds"): inventory commit → catalog row.
            meters.timer("catalog.event.lag").record(Duration.between(occurredAt, Instant.now()));
        }
        meters.counter("catalog.events", "type", type, "applied", String.valueOf(applied)).increment();
        log.debug("{} {}:{} v{} applied={}", type, store, product, version, applied);
    }
}
