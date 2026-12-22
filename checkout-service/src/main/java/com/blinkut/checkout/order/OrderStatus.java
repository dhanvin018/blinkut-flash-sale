package com.blinkut.checkout.order;

/** ADR 0003 state machine. Transitions are the saga's (Dhanvin's) code; this only names the states. */
public enum OrderStatus {
    PAYMENT_PENDING,
    PAID,
    CONFIRMED,
    FAILED,
    EXPIRED,
    REFUNDING,
    CANCELLED
}
