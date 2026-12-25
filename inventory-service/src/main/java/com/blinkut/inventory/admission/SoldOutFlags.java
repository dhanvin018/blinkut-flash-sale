package com.blinkut.inventory.admission;

import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * "This item is sold out" hints, so a sold-out request is answered without touching the database
 * (O1 fix 1, ADR 0005 §3). The hot row's lock queue was full of requests that could only ever get 409.
 *
 * <p>Safety: the flag can only cause a 409 that is briefly too early (an undersell for a moment),
 * never an oversell: every real reserve still goes through the guarded UPDATE.
 *
 * <p>The hint is per quantity (O25): failing to get 5 units says nothing about getting 1. It keeps the
 * smallest quantity that failed and refuses only requests for that many or more. It is set when a
 * reserve finds no stock, cleared after any transaction that gives stock back commits (release, seed),
 * and expires after {@code maxAge} as a backstop (e.g. stock returned by another instance).
 */
@Component
public class SoldOutFlags {

    /** The smallest quantity known to be unavailable, until when we believe it. */
    private record Hint(int minQty, long until) {
        boolean live() {
            return System.nanoTime() - until < 0;
        }
    }

    private final ConcurrentHashMap<String, Hint> hints = new ConcurrentHashMap<>();
    /** Bumped every time stock comes back; see {@link #markSoldOut}. */
    private final ConcurrentHashMap<String, Long> epochs = new ConcurrentHashMap<>();
    private final long maxAgeNanos;

    public SoldOutFlags(@Value("${inventory.admission.sold-out-max-age:PT2S}") Duration maxAge) {
        this.maxAgeNanos = maxAge.toNanos();
    }

    private static String key(String store, String product) {
        return store + ":" + product;
    }

    public boolean isSoldOut(String store, String product, int qty) {
        Hint hint = hints.get(key(store, product));
        if (hint == null) {
            return false;
        }
        if (!hint.live()) {
            hints.remove(key(store, product), hint);
            return false;
        }
        return qty >= hint.minQty();
    }

    /** Read before trying the database; pass it to {@link #markSoldOut}. */
    public long epoch(String store, String product) {
        return epochs.getOrDefault(key(store, product), 0L);
    }

    /**
     * Records that {@code qty} units were not available, unless stock came back since {@code epochSeen} was read. Without this check:
     * T1 reserve finds 0 → T2 release commits and clears → T1 sets the flag → 409s for a unit that is
     * there, until the flag expires. With it, T1 sees the epoch moved and doesn't set it.
     */
    public void markSoldOut(String store, String product, int qty, long epochSeen) {
        String k = key(store, product);
        Hint failed = new Hint(qty, System.nanoTime() + maxAgeNanos);
        // compute() runs atomically per key: the epoch check and the put can't interleave with a clear.
        epochs.compute(k, (key, epoch) -> {
            if ((epoch == null ? 0L : epoch) == epochSeen) {
                // Keep a live hint for a smaller quantity: it already covers this one.
                hints.merge(key, failed, (old, now) -> old.live() && old.minQty() < now.minQty() ? old : now);
            }
            return epoch;
        });
    }

    private void clear(String k) {
        epochs.compute(k, (key, epoch) -> {
            hints.remove(key);
            return (epoch == null ? 0L : epoch) + 1;
        });
    }

    /**
     * Clears the flag once the current transaction commits (stock is only really back then). Clearing
     * before the commit would let a reserve read the old level, find 0, and set the flag again.
     * Outside a transaction it clears at once.
     */
    public void clearAfterCommit(String store, String product) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    clear(key(store, product));
                }
            });
        } else {
            clear(key(store, product));
        }
    }
}
