package com.blinkut.inventory.admission;

import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Admission control in front of the database (ADR 0005 §2): a bounded, first-come-first-served line per
 * item (the "waiting room" for a flash product) plus a global cap on reserves in flight.
 *
 * <p>Why per item: a hot item's reserves are serialised by its stock row lock, so more than a couple in
 * flight only hold pool connections while they wait, starving every other item. Why bounded: an
 * unbounded line turns a spike into multi-second latency for everyone (Little's law: wait = line length ×
 * time per reserve); past the bound we say "429, come back in N seconds" (backpressure) instead.
 */
@Component
public class WaitingRoom {

    /** The outcome for one request. */
    public sealed interface Admission<T> {
        record Served<T>(T value) implements Admission<T> {}
        record Shed<T>(String reason, int retryAfterSeconds) implements Admission<T> {}
    }

    private record Line(Semaphore permits, AtomicInteger waiting) {}

    private final ConcurrentHashMap<String, Line> lines = new ConcurrentHashMap<>();
    private final Semaphore global;
    private final int perItem;
    private final int maxWaitingPerItem;
    private final long maxWaitNanos;
    private final MeterRegistry meters;
    /** Moving average of the time one admitted reserve takes, for Retry-After. */
    private final AtomicLong avgServiceNanos = new AtomicLong(TimeUnit.MILLISECONDS.toNanos(5));
    private final AtomicInteger waitingTotal = new AtomicInteger();

    public WaitingRoom(
            @Value("${inventory.admission.per-item:2}") int perItem,
            @Value("${inventory.admission.global:8}") int global,
            @Value("${inventory.admission.max-waiting-per-item:400}") int maxWaitingPerItem,
            @Value("${inventory.admission.max-wait:PT2S}") Duration maxWait,
            MeterRegistry meters) {
        this.perItem = perItem;
        this.global = new Semaphore(global, true);
        this.maxWaitingPerItem = maxWaitingPerItem;
        this.maxWaitNanos = maxWait.toNanos();
        this.meters = meters;
        meters.gauge("reserve.waiting", waitingTotal);
    }

    public <T> Admission<T> admit(String store, String product, Supplier<T> work) {
        Line line = lines.computeIfAbsent(store + ":" + product,
                k -> new Line(new Semaphore(perItem, true), new AtomicInteger()));

        // 1. Line full: refuse now, without waiting (the cheapest possible answer).
        if (line.waiting().incrementAndGet() > maxWaitingPerItem) {
            line.waiting().decrementAndGet();
            return shed("line_full", maxWaitingPerItem);
        }
        waitingTotal.incrementAndGet();
        long deadline = System.nanoTime() + maxWaitNanos;
        boolean itemPermit = false;
        boolean globalPermit = false;
        try {
            // 2. Wait our turn: item first, then global (always this order, so no deadlock).
            itemPermit = line.permits().tryAcquire(maxWaitNanos, TimeUnit.NANOSECONDS);
            if (itemPermit) {
                globalPermit = global.tryAcquire(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
            }
            int ahead = line.waiting().get();
            line.waiting().decrementAndGet();
            waitingTotal.decrementAndGet();
            if (!itemPermit || !globalPermit) {
                return shed("wait_timeout", ahead);
            }
            // 3. Our turn.
            long start = System.nanoTime();
            T value = work.get();
            long took = System.nanoTime() - start;
            avgServiceNanos.updateAndGet(avg -> avg + (took - avg) / 16); // EWMA, weight 1/16
            return new Admission.Served<>(value);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            line.waiting().decrementAndGet();
            waitingTotal.decrementAndGet();
            return shed("interrupted", 1);
        } finally {
            if (globalPermit) global.release();
            if (itemPermit) line.permits().release();
        }
    }

    /** Retry-After from Little's law: the line ahead × time per reserve ÷ reserves in parallel, at least 1 s. */
    private <T> Admission<T> shed(String reason, int ahead) {
        meters.counter("reserve.shed", "reason", reason).increment();
        double seconds = (double) ahead * avgServiceNanos.get() / perItem / 1e9;
        return new Admission.Shed<>(reason, (int) Math.max(1, Math.ceil(seconds)));
    }
}
