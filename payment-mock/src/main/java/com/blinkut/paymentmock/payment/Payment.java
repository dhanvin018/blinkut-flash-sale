package com.blinkut.paymentmock.payment;

import java.time.Instant;

/**
 * One payment, held in memory: a mock, so a restart forgets every payment (checkout's reconciliation
 * then gets 404; it must treat that as "unknown", DECISIONS #52). Every status change is a guarded
 * transition, the same rule as the reservation and order tables: it happens only from the expected
 * state, so a cancel racing the outcome has one winner.
 */
public final class Payment {

    private final String paymentId;
    private final String orderId;
    private final long amount;
    private final Instant createdAt;
    private PaymentStatus status = PaymentStatus.PENDING;

    Payment(String paymentId, String orderId, long amount, Instant createdAt) {
        this.paymentId = paymentId;
        this.orderId = orderId;
        this.amount = amount;
        this.createdAt = createdAt;
    }

    /** Moves {@code from → to} only if the payment is in {@code from} now. */
    synchronized boolean transition(PaymentStatus from, PaymentStatus to) {
        if (status != from) {
            return false;
        }
        status = to;
        return true;
    }

    public synchronized PaymentStatus status() {
        return status;
    }

    public String paymentId() {
        return paymentId;
    }

    public String orderId() {
        return orderId;
    }

    public long amount() {
        return amount;
    }

    public Instant createdAt() {
        return createdAt;
    }
}
