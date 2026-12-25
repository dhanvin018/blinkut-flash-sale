package com.blinkut.gateway.eval;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestClient;

/**
 * {@code POST /api/eval/stores}: demo store locations for the nearest-store bonus (ADR 0006 §6). Our own
 * addition, next to the brief's setup hook and behind the same flag. Validated here too, so bad input is a
 * 400 rather than a failed internal call.
 */
@RestController
@ConditionalOnProperty(name = "eval.hooks.enabled", havingValue = "true")
class EvalStoresController {

    private final RestClient inventory;

    EvalStoresController(RestClient.Builder http, @Value("${services.inventory-url}") String inventoryUrl) {
        this.inventory = http.baseUrl(inventoryUrl)
                .requestInterceptor(com.blinkut.gateway.observability.Correlation.propagate()).build();
    }

    record StoreLocation(
            @JsonProperty("store_id") @NotBlank @Size(max = 64) String storeId,
            @NotNull @DecimalMin("-90") @DecimalMax("90") Double lat,
            @NotNull @DecimalMin("-180") @DecimalMax("180") Double lng) {}

    record StoresRequest(@NotEmpty @Size(max = 500) List<@NotNull @Valid StoreLocation> stores) {}

    @PostMapping("/api/eval/stores")
    ResponseEntity<Void> setLocations(@Valid @RequestBody StoresRequest request) {
        inventory.post().uri("/internal/eval/stores")
                .contentType(MediaType.APPLICATION_JSON).body(request)
                .retrieve().toBodilessEntity();
        return ResponseEntity.noContent().build();
    }
}
