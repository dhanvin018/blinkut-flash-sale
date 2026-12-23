package com.blinkut.catalog.stock;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * A short-lived cache of one store's product list (M5 caching, DECISIONS #91).
 *
 * <p>Correct invalidation: the stock consumer evicts a store's entry right after it applies a newer
 * event for that store, so a cached list is at most one event behind for a moment, never minutes.
 * The max age is only a backstop. In memory, not Redis: there is one catalog instance (one VM), and a
 * local map needs no network hop on the hot read path. With several instances this breaks: they share
 * one consumer group, so only the instance that applied an event would evict, and the others would serve
 * a stale list until the max age. Scaling out needs Redis or a broadcast of evictions (OPTIMIZATIONS O16).
 */
@Component
public class StoreCatalogCache {

    private record Entry(List<StockProjection.ProductStock> products, long loadedAtNanos) {}

    private final ConcurrentHashMap<String, Entry> entries = new ConcurrentHashMap<>();
    private final long maxAgeNanos;

    public StoreCatalogCache(@Value("${catalog.cache.max-age:PT2S}") Duration maxAge) {
        this.maxAgeNanos = maxAge.toNanos();
    }

    public List<StockProjection.ProductStock> get(String storeId, Supplier<List<StockProjection.ProductStock>> load) {
        long now = System.nanoTime();
        Entry e = entries.get(storeId);
        if (e != null && now - e.loadedAtNanos() < maxAgeNanos) {
            return e.products();
        }
        List<StockProjection.ProductStock> fresh = load.get();
        entries.put(storeId, new Entry(fresh, now));
        return fresh;
    }

    public void evict(String storeId) {
        entries.remove(storeId);
    }
}
