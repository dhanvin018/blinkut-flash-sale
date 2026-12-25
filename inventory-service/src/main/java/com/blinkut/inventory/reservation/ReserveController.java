package com.blinkut.inventory.reservation;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import com.blinkut.inventory.admission.SoldOutFlags;
import com.blinkut.inventory.admission.WaitingRoom;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpHeaders;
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
    private final WaitingRoom waitingRoom;
    private final SoldOutFlags soldOut;
    private final MeterRegistry meters;

    public ReserveController(ReservationService reservations, WaitingRoom waitingRoom, SoldOutFlags soldOut,
            MeterRegistry meters) {
        this.reservations = reservations;
        this.waitingRoom = waitingRoom;
        this.soldOut = soldOut;
        this.meters = meters;
    }

    public record ReserveRequest(
            @JsonProperty("store_id") @NotBlank @Size(max = 64) String storeId,
            @JsonProperty("product_id") @NotBlank @Size(max = 64) String productId,
            @Min(1) @Max(MAX_QTY) int qty) {}

    /**
     * Three gates, cheapest first (ADR 0005): sold-out hint (no database), waiting room (bounded line,
     * 429 + Retry-After when full), then the guarded reserve. Only the last one can take stock, so the
     * first two can make us say "no" early but never sell a unit twice.
     */
    @PostMapping("/api/cart/reserve")
    public ResponseEntity<Map<String, Object>> reserve(
            @RequestHeader("X-User-Id") @NotBlank @Size(max = 128) String userId,
            @Valid @RequestBody ReserveRequest request) {
        String store = request.storeId();
        String product = request.productId();

        if (soldOut.isSoldOut(store, product, request.qty())) {
            meters.counter("reserve.outcome", "result", "sold_out_fast").increment();
            // A retry from someone who already holds a unit still gets it back (idempotent reserve).
            return reservations.liveHold(userId, store, product)
                    .map(id -> reply(HttpStatus.OK, Map.<String, Object>of("reservation_id", id)))
                    .orElseGet(() -> reply(HttpStatus.CONFLICT, Map.of("error", "sold_out")));
        }

        long epoch = soldOut.epoch(store, product);
        return switch (waitingRoom.admit(store, product,
                () -> reservations.reserve(userId, store, product, request.qty()))) {
            case WaitingRoom.Admission.Served<ReserveResult>(ReserveResult.Reserved(UUID id, boolean existing)) -> {
                meters.counter("reserve.outcome", "result", existing ? "existing" : "reserved").increment();
                yield reply(existing ? HttpStatus.OK : HttpStatus.CREATED, Map.of("reservation_id", id));
            }
            case WaitingRoom.Admission.Served<ReserveResult>(ReserveResult.SoldOut s) -> {
                soldOut.markSoldOut(store, product, request.qty(), epoch);
                meters.counter("reserve.outcome", "result", "sold_out").increment();
                yield reply(HttpStatus.CONFLICT, Map.of("error", "sold_out"));
            }
            case WaitingRoom.Admission.Shed<ReserveResult>(String reason, int retryAfter) -> {
                meters.counter("reserve.outcome", "result", "shed").increment();
                yield ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                        .header(HttpHeaders.RETRY_AFTER, String.valueOf(retryAfter))
                        .body(Map.of("error", "busy", "reason", reason, "retry_after_seconds", retryAfter));
            }
        };
    }

    private static ResponseEntity<Map<String, Object>> reply(HttpStatus status, Map<String, Object> body) {
        return ResponseEntity.status(status).body(body);
    }
}
