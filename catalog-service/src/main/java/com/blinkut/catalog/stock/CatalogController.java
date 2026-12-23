package com.blinkut.catalog.stock;

import jakarta.validation.constraints.Pattern;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/**
 * {@code GET /api/stores/:storeId/products} (brief contract). Reads only the catalog's own copy: a slow
 * or down inventory can't slow this down (M5 "catalog stays up when inventory is slow", ADR 0005).
 */
@RestController
class CatalogController {

    private final StockProjection projection;
    private final StoreCatalogCache cache;

    CatalogController(StockProjection projection, StoreCatalogCache cache) {
        this.projection = projection;
        this.cache = cache;
    }

    @GetMapping("/api/stores/{storeId}/products")
    ResponseEntity<Map<String, Object>> products(
            @PathVariable @Pattern(regexp = "[A-Za-z0-9._:-]{1,64}") String storeId) {
        List<Map<String, Object>> products = cache.get(storeId, () -> projection.byStore(storeId)).stream()
                .map(p -> Map.<String, Object>of(
                        "product_id", p.productId(),
                        "available", p.available(),
                        "in_stock", p.available() > 0,
                        "version", p.version(),
                        "updated_at", p.updatedAt().toString()))
                .toList();
        // Clients and proxies may reuse it for 1 s: "available" is a display hint; the reserve call is
        // the authority (it can still answer 409).
        return ResponseEntity.ok()
                .cacheControl(CacheControl.maxAge(Duration.ofSeconds(1)).cachePublic())
                .body(Map.of("store_id", storeId, "products", products));
    }
}
