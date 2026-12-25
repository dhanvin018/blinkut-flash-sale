package com.blinkut.inventory.reservation;

import java.util.UUID;

/**
 * The inventory contract (ADR 0002). Every method is safe under any amount of concurrency:
 * stock can never go below zero, and stock is returned at most once per reservation.
 *
 * <p>Implementation: {@link JdbcReservationService} (written by Dhanvin).
 */
public interface ReservationService {

    /**
     * Takes {@code qty} units of one product at one store for a user, for the reservation TTL.
     *
     * <ul>
     *   <li>Enough stock: one guarded UPDATE on stock + INSERT reservation (HELD) in one transaction
     *       → {@link ReserveResult.Reserved} with {@code existing = false}.</li>
     *   <li>The user already holds a HELD reservation for this store + product (a retried call):
     *       → the existing reservation, {@code existing = true}; stock is NOT taken again (ADR 0002 §7).</li>
     *   <li>Not enough stock → {@link ReserveResult.SoldOut}; nothing is written.</li>
     * </ul>
     */
    ReserveResult reserve(String userId, String storeId, String productId, int qty);

    /**
     * {@link #reserve} at one candidate store of a nearest-store search. Same guards, plus: at most one
     * nearest hold per user and product across <em>all</em> stores (ADR 0006 §4). So the returned
     * reservation can be at another store than {@code storeId} when {@code existing} is true.
     */
    ReserveResult reserveForNearest(String userId, String storeId, String productId, int qty);

    /**
     * Moves a reservation HELD → RELEASED and returns its stock, both in one transaction, only if it
     * was still HELD (ADR 0002 §5). Safe to call any number of times, from any number of threads.
     *
     * @return true if this call released it (and returned the stock); false if it was already
     *     RELEASED or CONFIRMED, or doesn't exist
     */
    boolean release(UUID reservationId, ReleaseReason reason);

    /**
     * The user's live (HELD, not expired) reservation for this item, if any. A plain read: no lock, no
     * stock row. Used by the sold-out short-circuit so a retry still gets its hold back (ADR 0005 §3).
     */
    java.util.Optional<UUID> liveHold(String userId, String storeId, String productId);

    /**
     * Moves a reservation HELD → CONFIRMED (the payment succeeded), only if it is still HELD
     * <em>and</em> not past {@code expires_at} (lazy expiry, DECISIONS #37). Stock is not touched: the
     * units left {@code available} at reserve time. Safe to call any number of times, from any number
     * of threads, and concurrently with {@link #release} and the sweeper: exactly one of them wins.
     *
     * @return {@link ConfirmResult.Confirmed} if this call confirmed it; otherwise why not
     */
    ConfirmResult confirm(UUID reservationId);
}
