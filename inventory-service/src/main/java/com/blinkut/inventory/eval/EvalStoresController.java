package com.blinkut.inventory.eval;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * Internal half of {@code POST /api/eval/stores}: sets demo store locations (ADR 0006 §6). Exists only
 * when {@code EVAL_HOOKS_ENABLED=true}; {@code /internal/**} is never routed by the gateway.
 */
@RestController
@ConditionalOnProperty(name = "eval.hooks.enabled", havingValue = "true")
class EvalStoresController {

    private final JdbcClient jdbc;

    EvalStoresController(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    record StoreLocation(
            @JsonProperty("store_id") @NotBlank @Size(max = 64) String storeId,
            @NotNull @DecimalMin("-90") @DecimalMax("90") Double lat,
            @NotNull @DecimalMin("-180") @DecimalMax("180") Double lng) {}

    record StoresRequest(@NotEmpty @Size(max = 500) List<@NotNull @Valid StoreLocation> stores) {}

    @PostMapping("/internal/eval/stores")
    @Transactional
    public ResponseEntity<Void> setLocations(@Valid @RequestBody StoresRequest request) {
        // Sorted, so two overlapping calls lock rows in the same order and can't deadlock.
        request.stores().stream().sorted(java.util.Comparator.comparing(StoreLocation::storeId)).forEach(s ->
                jdbc.sql("""
                        INSERT INTO store_location (store_id, lat, lng) VALUES (:id, :lat, :lng)
                        ON CONFLICT (store_id)
                        DO UPDATE SET lat = EXCLUDED.lat, lng = EXCLUDED.lng, updated_at = now()
                        """)
                        .param("id", s.storeId()).param("lat", s.lat()).param("lng", s.lng())
                        .update());
        return ResponseEntity.noContent().build();
    }
}
