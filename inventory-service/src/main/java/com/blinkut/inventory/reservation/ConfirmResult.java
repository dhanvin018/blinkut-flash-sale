package com.blinkut.inventory.reservation;

import java.util.UUID;

/**
 * Outcome of {@link ReservationService#confirm}. A sealed type and not a boolean, because "0 rows
 * updated" has two causes that need opposite reactions from the saga (ADR 0003 step 3):
 * a duplicate confirm is fine, a rejected one means the customer paid for a unit we no longer hold.
 */
public sealed interface ConfirmResult {

    /** This call moved the hold HELD → CONFIRMED. The unit is sold for good. */
    record Confirmed(UUID reservationId) implements ConfirmResult {}

    /** It was already CONFIRMED (a duplicate webhook or event): nothing changed, treat as success. */
    record AlreadyConfirmed(UUID reservationId) implements ConfirmResult {}

    /** The hold is dead (expired, or released): nothing changed; the saga must refund. */
    record Rejected(UUID reservationId, Why why) implements ConfirmResult {}

    /** No reservation with this id. A bug or a forged message, never a normal flow. */
    record NotFound(UUID reservationId) implements ConfirmResult {}

    enum Why {
        /** Still HELD in the table, but past {@code expires_at}; the sweeper hasn't released it yet. */
        EXPIRED,
        /** Already RELEASED (expired and swept, cancelled, or payment failed). */
        RELEASED
    }
}
