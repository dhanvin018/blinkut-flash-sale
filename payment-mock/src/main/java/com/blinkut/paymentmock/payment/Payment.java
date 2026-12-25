package com.blinkut.paymentmock.payment;

import java.time.Instant;

/** One payment, as read from the {@code payments} table. Changes go through {@link PaymentRepository}. */
public record Payment(String paymentId, String orderId, long amount, PaymentStatus status, Instant createdAt,
        String correlationId) {}
