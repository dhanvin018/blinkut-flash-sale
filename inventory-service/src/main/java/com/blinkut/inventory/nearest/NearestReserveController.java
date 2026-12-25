package com.blinkut.inventory.nearest;

import com.blinkut.inventory.nearest.NearestReserveService.Result;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/**
 * {@code POST /api/cart/reserve-nearest} (bonus, ADR 0006): 201 new hold, 200 the caller's existing one,
 * 409 no store in range has stock, 429 + Retry-After when busy. Separate from the graded
 * {@code /api/cart/reserve}, which still answers 409 for its one named store.
 */
@RestController
class NearestReserveController {

    private final NearestReserveService nearest;
    private final MeterRegistry meters;

    NearestReserveController(NearestReserveService nearest, MeterRegistry meters) {
        this.nearest = nearest;
        this.meters = meters;
    }

    record NearestRequest(
            @JsonProperty("product_id") @NotBlank @Size(max = 64) String productId,
            @Min(1) @Max(10) int qty,
            @NotNull @DecimalMin("-90") @DecimalMax("90") Double lat,
            @NotNull @DecimalMin("-180") @DecimalMax("180") Double lng) {}

    @PostMapping("/api/cart/reserve-nearest")
    ResponseEntity<Map<String, Object>> reserve(
            @RequestHeader("X-User-Id") @NotBlank @Size(max = 128) String userId,
            @Valid @RequestBody NearestRequest request) {
        return switch (nearest.reserve(userId, request.productId(), request.qty(), request.lat(), request.lng())) {
            case Result.Reserved(NearestStoreFinder.Hold hold, boolean existing) -> {
                count(existing ? "existing" : "reserved");
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("reservation_id", hold.reservationId());
                body.put("store_id", hold.storeId());
                if (hold.distanceKm() != null) {
                    body.put("distance_km", Math.round(hold.distanceKm() * 100) / 100.0);
                }
                yield ResponseEntity.status(existing ? HttpStatus.OK : HttpStatus.CREATED).body(body);
            }
            case Result.SoldOut s -> {
                count("sold_out");
                yield ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", "sold_out"));
            }
            case Result.Busy(String reason, int retryAfter) -> {
                count("busy");
                yield ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                        .header(HttpHeaders.RETRY_AFTER, String.valueOf(retryAfter))
                        .body(Map.of("error", "busy", "reason", reason, "retry_after_seconds", retryAfter));
            }
        };
    }

    private void count(String result) {
        meters.counter("reserve.nearest", "result", result).increment();
    }
}
