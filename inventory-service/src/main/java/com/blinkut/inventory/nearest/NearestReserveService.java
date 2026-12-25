package com.blinkut.inventory.nearest;

import com.blinkut.inventory.admission.WaitingRoom;
import com.blinkut.inventory.nearest.NearestStoreFinder.Candidate;
import com.blinkut.inventory.nearest.NearestStoreFinder.Hold;
import com.blinkut.inventory.reservation.ReservationService;
import com.blinkut.inventory.reservation.ReserveResult;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * Reserve at the nearest store that has stock (ADR 0006). Deliberately NOT one transaction: each store is
 * tried in its own short one, so a lost race never keeps a hot row locked while we try the next store,
 * and two searches visiting stores in opposite orders can't deadlock.
 */
@Service
public class NearestReserveService {

    public sealed interface Result {
        record Reserved(Hold hold, boolean existing) implements Result {}
        /** A fresh read found no store in range with enough stock. */
        record SoldOut() implements Result {}
        /** Stock may remain, but we couldn't get to it in time. */
        record Busy(String reason, int retryAfterSeconds) implements Result {}
    }

    /** Each round re-reads the candidates; losing every store three times over means a stampede. */
    private static final int MAX_ROUNDS = 3;

    private final NearestStoreFinder stores;
    private final ReservationService reservations;
    private final WaitingRoom waitingRoom;
    private final long budgetNanos;

    NearestReserveService(NearestStoreFinder stores, ReservationService reservations, WaitingRoom waitingRoom,
            @Value("${inventory.nearest.budget:PT2S}") Duration budget) {
        this.stores = stores;
        this.reservations = reservations;
        this.waitingRoom = waitingRoom;
        this.budgetNanos = budget.toNanos();
    }

    public Result reserve(String userId, String productId, int qty, double lat, double lng) {
        // A retry gets its hold back even if everything has sold out since. Only a shortcut: concurrent
        // retries that both miss it are caught by the unique index inside the reserve.
        Optional<Hold> held = stores.liveNearestHold(userId, productId, lat, lng);
        if (held.isPresent()) {
            return new Result.Reserved(held.get(), true);
        }

        long start = System.nanoTime();
        for (int round = 0; round < MAX_ROUNDS; round++) {
            List<Candidate> candidates = stores.candidates(productId, qty, lat, lng);
            if (candidates.isEmpty()) {
                // The user's own concurrent request may have just taken the last unit.
                return stores.liveNearestHold(userId, productId, lat, lng)
                        .<Result>map(h -> new Result.Reserved(h, true))
                        .orElseGet(Result.SoldOut::new);
            }
            for (Candidate c : candidates) {
                // Checked before each store; one attempt can wait up to 2 s more in the waiting room, so
                // the total stays under the gateway's 5 s read timeout.
                if (System.nanoTime() - start > budgetNanos) {
                    return new Result.Busy("search_timeout", 1);
                }
                // The sold-out hint is not used: the read above is fresher than the hint.
                switch (waitingRoom.admit(c.storeId(), productId,
                        () -> reservations.reserveForNearest(userId, c.storeId(), productId, qty))) {
                    case WaitingRoom.Admission.Served<ReserveResult>(ReserveResult.Reserved r) -> {
                        // An existing hold can be at another store than the one we just tried.
                        Hold hold = r.existing()
                                ? stores.byId(r.reservationId(), lat, lng)
                                : new Hold(r.reservationId(), c.storeId(), c.distanceKm());
                        return new Result.Reserved(hold, r.existing());
                    }
                    case WaitingRoom.Admission.Served<ReserveResult>(ReserveResult.SoldOut s) -> {
                        // Someone took it between our read and our turn: next nearest.
                    }
                    case WaitingRoom.Admission.Shed<ReserveResult>(String reason, int retryAfter) -> {
                        return new Result.Busy(reason, retryAfter);
                    }
                }
            }
        }
        return new Result.Busy("contention", 1);
    }
}
