package com.blinkut.paymentmock.payment;

/**
 * PENDING → SUCCEEDED | FAILED (outcome after the delay) | CANCELLED (checkout gave up first);
 * SUCCEEDED → REFUNDED. Every other state is terminal.
 */
public enum PaymentStatus {
    PENDING,
    SUCCEEDED,
    FAILED,
    CANCELLED,
    REFUNDED
}
