package com.blinkut.inventory.reservation;

/** Why a HELD reservation was released (ADR 0002 §4). Stored in {@code reservation.release_reason}. */
public enum ReleaseReason {
    EXPIRED,
    CANCELLED,
    PAYMENT_FAILED
}
