package com.blinkut.inventory.reservation;

import java.util.UUID;

/** Outcome of {@link ReservationService#reserve}. A sealed type, so callers must handle both cases. */
public sealed interface ReserveResult {

    /** @param existing true when a retry returned the user's existing HELD reservation */
    record Reserved(UUID reservationId, boolean existing) implements ReserveResult {}

    /** Not enough stock. Maps to HTTP 409. */
    record SoldOut() implements ReserveResult {}
}
