package com.blinkut.inventory.outbox;

import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

/**
 * Runs {@link OutboxRelay} every {@code outbox.relay.interval} (100 ms) on its own thread. Off with
 * {@code outbox.relay.enabled=false} (tests that drive the relay themselves).
 *
 * <p>Its own scheduler, not {@code @Scheduled}: the relay must not depend on, or switch on, any other
 * service's scheduled jobs. As a SmartLifecycle in the last phase it starts after everything it uses
 * and stops first on shutdown, before the producer and the connection pool close.
 */
@Component
@ConditionalOnProperty(name = "outbox.relay.enabled", havingValue = "true", matchIfMissing = true)
class OutboxRelayRunner implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelayRunner.class);

    private final OutboxRelay relay;
    private final Duration interval;
    private ScheduledExecutorService scheduler;
    private volatile boolean running;

    OutboxRelayRunner(OutboxRelay relay, @Value("${outbox.relay.interval:PT0.1S}") Duration interval) {
        this.relay = relay;
        this.interval = interval;
    }

    @Override
    public void start() {
        scheduler = Executors.newSingleThreadScheduledExecutor(
                Thread.ofPlatform().name("outbox-relay").daemon().factory());
        // Fixed delay, not fixed rate: a slow batch is never overlapped by the next run.
        scheduler.scheduleWithFixedDelay(this::tick, interval.toMillis(), interval.toMillis(),
                TimeUnit.MILLISECONDS);
        running = true;
    }

    private void tick() {
        try {
            int n = relay.publishPending();
            if (n > 0) {
                log.debug("outbox relay published {} events", n);
            }
        } catch (Exception e) {
            // An exception escaping a scheduled task cancels all its future runs: catch everything.
            log.warn("outbox relay batch failed, retrying next run: {}", e.getMessage());
        }
    }

    @Override
    public void stop() {
        running = false;
        scheduler.shutdown();
        try {
            if (!scheduler.awaitTermination(5, TimeUnit.SECONDS)) {
                scheduler.shutdownNow(); // the batch rolls back and is sent again after restart
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            scheduler.shutdownNow();
        }
    }

    @Override
    public boolean isRunning() {
        return running;
    }
}
