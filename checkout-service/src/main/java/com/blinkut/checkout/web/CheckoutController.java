package com.blinkut.checkout.web;

import com.blinkut.checkout.order.CheckoutService;
import com.blinkut.checkout.order.OrderRepository;
import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/**
 * The brief's checkout contract. Reached only through the gateway, which validated the JWT and set
 * {@code X-User-Id} (ADR 0001 D2).
 *
 * <ul>
 *   <li>{@code POST /api/checkout {"reservation_id"}} + {@code Idempotency-Key}: 201 new order, 200 the
 *       existing order of that reservation, the stored reply for a retry, 422 key reused for another
 *       request, 409 still in progress or reservation not held, 404 not found or not yours, 503 inventory down.</li>
 *   <li>{@code GET /api/orders/:id}: the caller's order, 404 for anyone else's.</li>
 * </ul>
 */
@RestController
public class CheckoutController {

    /** Printable ASCII, no spaces, bounded: the key is stored and part of a primary key. */
    private static final Pattern KEY = Pattern.compile("[\\x21-\\x7E]{1,128}");

    private final CheckoutService checkout;
    private final OrderRepository orders;

    public CheckoutController(CheckoutService checkout, OrderRepository orders) {
        this.checkout = checkout;
        this.orders = orders;
    }

    public record CheckoutRequest(@JsonProperty("reservation_id") @NotNull UUID reservationId) {}

    @PostMapping("/api/checkout")
    public ResponseEntity<String> checkout(
            @RequestHeader("X-User-Id") String userId,
            @RequestHeader(value = "Idempotency-Key", required = false) String key,
            @Valid @RequestBody CheckoutRequest request) {
        if (key == null || !KEY.matcher(key).matches()) {
            return ResponseEntity.badRequest().contentType(MediaType.APPLICATION_JSON)
                    .body("{\"error\":\"idempotency_key_required\"}");
        }
        return checkout.checkout(userId, key, request.reservationId()).toResponse();
    }

    @GetMapping("/api/orders/{id}")
    public ResponseEntity<String> order(@RequestHeader("X-User-Id") String userId, @PathVariable String id) {
        UUID orderId;
        try {
            orderId = UUID.fromString(id);
        } catch (IllegalArgumentException e) {
            return notFound();
        }
        return orders.findByIdAndUser(orderId, userId)
                .map(o -> ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(checkout.render(o)))
                .orElseGet(CheckoutController::notFound);
    }

    private static ResponseEntity<String> notFound() {
        return ResponseEntity.status(404).contentType(MediaType.APPLICATION_JSON).body("{\"error\":\"not_found\"}");
    }
}
