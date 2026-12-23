package com.blinkut.gateway.eval;

import com.blinkut.gateway.auth.TokenIssuer;
import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.IntStream;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestClient;

/**
 * {@code POST /api/eval/setup} (brief: test-hook contract, kept exactly). Seeds stock in inventory and
 * returns N fresh users with tokens. Public by design of the brief, so it exists only when
 * {@code EVAL_HOOKS_ENABLED=true}; switch it off after grading.
 */
@RestController
@ConditionalOnProperty(name = "eval.hooks.enabled", havingValue = "true")
class EvalSetupController {

    private final TokenIssuer tokens;
    private final RestClient inventory;

    EvalSetupController(TokenIssuer tokens, RestClient.Builder http,
            @Value("${services.inventory-url}") String inventoryUrl) {
        this.tokens = tokens;
        this.inventory = http.baseUrl(inventoryUrl)
                .requestInterceptor(com.blinkut.gateway.observability.Correlation.propagate()).build();
    }

    record SetupRequest(
            @JsonProperty("store_id") @NotBlank @Size(max = 64) String storeId,
            @JsonProperty("product_id") @NotBlank @Size(max = 64) String productId,
            @Min(0) @Max(1_000_000) int stock,
            @Min(1) @Max(10_000) int users) {}

    record EvalUser(String id, String token) {}

    record SetupResponse(List<EvalUser> users) {}

    @PostMapping("/api/eval/setup")
    SetupResponse setup(@Valid @RequestBody SetupRequest request) {
        inventory.post().uri("/internal/eval/seed")
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("store_id", request.storeId(), "product_id", request.productId(),
                        "stock", request.stock()))
                .retrieve()
                .toBodilessEntity();

        List<EvalUser> users = IntStream.range(0, request.users())
                .mapToObj(i -> "eval-" + UUID.randomUUID())
                .map(id -> new EvalUser(id, tokens.issue(id)))
                .toList();
        return new SetupResponse(users);
    }
}
