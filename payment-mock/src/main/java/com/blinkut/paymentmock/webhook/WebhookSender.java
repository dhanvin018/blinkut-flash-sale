package com.blinkut.paymentmock.webhook;

import com.blinkut.paymentmock.config.PaymentMockProperties;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.stereotype.Component;

/**
 * Delivers one webhook with at-least-once semantics, like a real provider (ADR 0003 D4): POST until a
 * 2xx, at most {@code maxAttempts} times, waiting {@code backoffBase × 2^(n-1)} plus up to 20% jitter
 * between attempts. Each attempt is signed again with a fresh {@code t}, over the same body bytes.
 *
 * <p>The scheduler only keeps time; every HTTP call runs on its own virtual thread, so a slow
 * receiver never delays other deliveries.
 */
@Component
public class WebhookSender implements DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(WebhookSender.class);

    private final PaymentMockProperties props;
    private final WebhookSigner signer;
    private final Clock clock;
    private final HttpClient http;
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().name("webhook-timer").daemon().factory());
    private final ExecutorService senders = Executors.newVirtualThreadPerTaskExecutor();

    public WebhookSender(PaymentMockProperties props, Clock clock) {
        this.props = props;
        this.signer = new WebhookSigner(props.webhookSecret());
        this.clock = clock;
        this.http = HttpClient.newBuilder().connectTimeout(props.requestTimeout()).build();
    }

    /** Starts delivering {@code body} after {@code delay}; returns immediately. */
    public void deliver(String eventId, byte[] body, Duration delay) {
        // The webhook carries the id of the request that created the payment (M7): checkout's logs for
        // the webhook then match the original checkout call.
        String correlation = com.blinkut.paymentmock.observability.Correlation.current();
        schedule(eventId, body, 1, delay, correlation);
    }

    private void schedule(String eventId, byte[] body, int attempt, Duration wait, String correlation) {
        timer.schedule(() -> senders.execute(() -> {
            try (var ignored = com.blinkut.paymentmock.observability.Correlation.use(correlation)) {
                attempt(eventId, body, attempt, correlation);
            }
        }), wait.toMillis(), TimeUnit.MILLISECONDS);
    }

    private void attempt(String eventId, byte[] body, int attempt, String correlation) {
        int status = post(body, correlation);
        if (status >= 200 && status < 300) {
            log.info("webhook delivered event={} attempt={} status={}", eventId, attempt, status);
            return;
        }
        if (attempt >= props.maxAttempts()) {
            // A real provider gives up too; checkout's reconciliation (GET status) covers this (ADR 0003 step 4).
            log.warn("webhook given up event={} attempts={} lastStatus={}", eventId, attempt, status);
            return;
        }
        Duration wait = backoff(attempt);
        log.info("webhook retry event={} attempt={} status={} nextInMs={}", eventId, attempt, status, wait.toMillis());
        schedule(eventId, body, attempt + 1, wait, correlation);
    }

    /** @return the HTTP status, or -1 when the call itself failed (connection refused, timeout) */
    private int post(byte[] body, String correlation) {
        long t = clock.instant().getEpochSecond();
        HttpRequest.Builder builder = HttpRequest.newBuilder(props.webhookUrl());
        if (correlation != null) {
            builder.header(com.blinkut.paymentmock.observability.Correlation.HEADER, correlation);
        }
        HttpRequest request = builder
                .timeout(props.requestTimeout())
                .header("Content-Type", "application/json")
                .header("X-Signature", signer.header(t, body))
                .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                .build();
        try {
            return http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
        } catch (java.io.IOException e) {
            return -1;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return -1;
        }
    }

    /** backoffBase × 2^(attempt-1), plus 0–20% jitter so retries from many payments don't line up. */
    Duration backoff(int attempt) {
        long base = props.backoffBase().toMillis() << (attempt - 1);
        long jitter = base == 0 ? 0 : ThreadLocalRandom.current().nextLong(base / 5 + 1);
        return Duration.ofMillis(base + jitter);
    }

    @Override
    public void destroy() {
        timer.shutdownNow();
        senders.shutdownNow();
    }
}
