package com.blinkut.inventory.reservation;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/**
 * {@code POST /api/cart/reserve} (brief: test-hook contract). Reached only through the gateway, which
 * validated the JWT and set {@code X-User-Id} from it (ADR 0001 D2); this service is not published.
 *
 * <p>201 new hold, 200 the caller's existing hold (a retry), 409 sold out, 400 invalid input.
 * 429 + Retry-After comes with spike protection (ADR 0005, Fri).
 */
@RestController
public class ReserveController {

    /** Per-request cap for a flash sale; also bounds how long one request holds the hot row. */
    static final int MAX_QTY = 10;

    private final ReservationService reservations;

    public ReserveController(ReservationService reservations) {
        this.reservations = reservations;
    }

    public record ReserveRequest(
            @JsonProperty("store_id") @NotBlank @Size(max = 64) String storeId,
            @JsonProperty("product_id") @NotBlank @Size(max = 64) String productId,
            @Min(1) @Max(MAX_QTY) int qty) {}

    @PostMapping("/api/cart/reserve")
    public ResponseEntity<Map<String, Object>> reserve(
            @RequestHeader("X-User-Id") @NotBlank @Size(max = 128) String userId,
            @Valid @RequestBody ReserveRequest request) {

        return switch (reservations.reserve(userId, request.storeId(), request.productId(), request.qty())) {
            case ReserveResult.Reserved(UUID id, boolean existing) -> ResponseEntity
                    .status(existing ? HttpStatus.OK : HttpStatus.CREATED)
                    .body(Map.of("reservation_id", id));
            case ReserveResult.SoldOut() -> ResponseEntity
                    .status(HttpStatus.CONFLICT)
                    .body(Map.of("error", "sold_out"));
        };
    }
}
