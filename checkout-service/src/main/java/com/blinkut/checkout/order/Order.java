package com.blinkut.checkout.order;

import java.time.Instant;
import java.util.UUID;

/** One row of {@code orders}: the saga's state (ADR 0003). */
public record Order(
        UUID id,
        String userId,
        UUID reservationId,
        String storeId,
        String productId,
        int qty,
        long amount,
        OrderStatus status,
        String paymentId,
        Instant createdAt,
        String correlationId) {}
