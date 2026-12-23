package com.blinkut.inventory.admission;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** ADR 0005 §2 as specification: per-item limit, bounded line, Retry-After, other items unaffected. */
class WaitingRoomTest {

    private static WaitingRoom room(int perItem, int global, int maxWaiting, Duration maxWait) {
        return new WaitingRoom(perItem, global, maxWaiting, maxWait, new SimpleMeterRegistry());
    }

    @Test
    @DisplayName("never more than per-item reserves of one item in flight")
    void perItemLimit() throws Exception {
        WaitingRoom room = room(2, 8, 100, Duration.ofSeconds(5));
        AtomicInteger inFlight = new AtomicInteger();
        AtomicInteger maxSeen = new AtomicInteger();
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<?>> all = new ArrayList<>();
            for (int i = 0; i < 40; i++) {
                all.add(pool.submit(() -> room.admit("s", "p", () -> {
                    maxSeen.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
                    sleep(5);
                    inFlight.decrementAndGet();
                    return 1;
                })));
            }
            for (Future<?> f : all) f.get(10, TimeUnit.SECONDS);
        }
        assertThat(maxSeen.get()).isEqualTo(2);
    }

    @Test
    @DisplayName("line full → shed at once with Retry-After ≥ 1; the line drains and later requests get in")
    void boundedLine() throws Exception {
        WaitingRoom room = room(1, 8, 2, Duration.ofSeconds(5));
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch started = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<WaitingRoom.Admission<Integer>> holder = pool.submit(() -> room.admit("s", "p", () -> {
                started.countDown();
                await(release);
                return 1;
            }));
            started.await();
            Future<WaitingRoom.Admission<Integer>> queued = pool.submit(() -> room.admit("s", "p", () -> 2));
            Future<WaitingRoom.Admission<Integer>> queued2 = pool.submit(() -> room.admit("s", "p", () -> 2));
            sleep(100); // holder is being served; 2 wait = the line is full (the one being served doesn't count)

            WaitingRoom.Admission<Integer> third = room.admit("s", "p", () -> 3);
            assertThat(third).isInstanceOfSatisfying(WaitingRoom.Admission.Shed.class, s -> {
                assertThat(s.reason()).isEqualTo("line_full");
                assertThat(s.retryAfterSeconds()).isGreaterThanOrEqualTo(1);
            });
            assertThat(room.admit("s", "other", () -> 4)).as("other items have their own line")
                    .isEqualTo(new WaitingRoom.Admission.Served<>(4));

            release.countDown();
            assertThat(holder.get(5, TimeUnit.SECONDS)).isEqualTo(new WaitingRoom.Admission.Served<>(1));
            assertThat(queued.get(5, TimeUnit.SECONDS)).isEqualTo(new WaitingRoom.Admission.Served<>(2));
            assertThat(queued2.get(5, TimeUnit.SECONDS)).isEqualTo(new WaitingRoom.Admission.Served<>(2));
        }
        assertThat(room.admit("s", "p", () -> 5)).isEqualTo(new WaitingRoom.Admission.Served<>(5));
    }

    @Test
    @DisplayName("waited too long → shed with wait_timeout, permit not leaked")
    void waitTimeout() throws Exception {
        WaitingRoom room = room(1, 8, 100, Duration.ofMillis(100));
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch started = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<?> holder = pool.submit(() -> room.admit("s", "p", () -> {
                started.countDown();
                await(release);
                return 1;
            }));
            started.await();
            assertThat(room.admit("s", "p", () -> 2)).isInstanceOfSatisfying(WaitingRoom.Admission.Shed.class,
                    s -> assertThat(s.reason()).isEqualTo("wait_timeout"));
            release.countDown();
            holder.get(5, TimeUnit.SECONDS);
        }
        assertThat(room.admit("s", "p", () -> 3)).isEqualTo(new WaitingRoom.Admission.Served<>(3));
    }

    @Test
    @DisplayName("an exception in the work releases the permits")
    void failureReleasesPermits() {
        WaitingRoom room = room(1, 1, 10, Duration.ofMillis(200));
        try {
            room.admit("s", "p", () -> { throw new IllegalStateException("boom"); });
        } catch (IllegalStateException expected) {
            // propagated to the caller
        }
        assertThat(room.admit("s", "p", () -> 1)).isEqualTo(new WaitingRoom.Admission.Served<>(1));
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
