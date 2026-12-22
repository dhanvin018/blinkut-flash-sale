package com.blinkut.inventory.eval;

import com.blinkut.inventory.reservation.StockAdmin;
import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * Internal half of {@code POST /api/eval/setup}: the gateway mints the users and tokens and calls this
 * to seed stock. Exists only when {@code EVAL_HOOKS_ENABLED=true}; never routed by the gateway.
 */
@RestController
@ConditionalOnProperty(name = "eval.hooks.enabled", havingValue = "true")
public class EvalSeedController {

    private final StockAdmin stockAdmin;

    public EvalSeedController(StockAdmin stockAdmin) {
        this.stockAdmin = stockAdmin;
    }

    public record SeedRequest(
            @JsonProperty("store_id") @NotBlank @Size(max = 64) String storeId,
            @JsonProperty("product_id") @NotBlank @Size(max = 64) String productId,
            @Min(0) @Max(1_000_000) int stock) {}

    @PostMapping("/internal/eval/seed")
    public ResponseEntity<Void> seed(@Valid @RequestBody SeedRequest request) {
        stockAdmin.seed(request.storeId(), request.productId(), request.stock());
        return ResponseEntity.noContent().build();
    }
}
