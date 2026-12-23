package com.blinkut.paymentmock.payment;

import com.blinkut.paymentmock.config.PaymentMockProperties;
import com.blinkut.paymentmock.webhook.WebhookSender;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.stereotype.Service;

/**
 * The mock provider (ADR 0003 D4). A payment is created PENDING; after a random delay its outcome is
 * drawn (fail with {@code failureRate}) and a signed webhook is sent, twice with {@code duplicateRate}.
 * Every change goes through {@link Payment#transition}, so cancel vs outcome and repeated refunds
 * each have exactly one winner.
 */
@Service
public class PaymentService implements DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(PaymentService.class);

    private final PaymentMockProperties props;
    private final WebhookSender webhooks;
    private final Clock clock;
    /** Keyed by order id: the order id is the payment's idempotency key (no double charge). */
    private final ConcurrentMap<String, Payment> byOrder = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Payment> byId = new ConcurrentHashMap<>();
    private final ScheduledExecutorService outcomes = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().name("payment-outcome").daemon().factory());

    public PaymentService(PaymentMockProperties props, WebhookSender webhooks, Clock clock) {
        this.props = props;
        this.webhooks = webhooks;
        this.clock = clock;
    }

    /** Result of {@link #create}: the payment, and whether this call created it. */
    public record Created(Payment payment, boolean isNew) {}

    /**
     * Creates the payment for {@code orderId}, or returns the existing one (a retried call).
     *
     * @throws AmountMismatchException if the order already has a payment with a different amount
     */
    public Created create(String orderId, long amount) {
        Payment fresh = new Payment("pay_" + UUID.randomUUID(), orderId, amount, clock.instant());
        // putIfAbsent is atomic: of two concurrent creates for one order, one wins and both get its payment.
        Payment existing = byOrder.putIfAbsent(orderId, fresh);
        if (existing != null) {
            if (existing.amount() != amount) {
                throw new AmountMismatchException(orderId, existing.amount(), amount);
            }
            return new Created(existing, false);
        }
        byId.put(fresh.paymentId(), fresh);
        Duration delay = randomDelay();
        // The outcome runs later on a timer thread: carry the creating request's correlation id there (M7).
        String correlation = com.blinkut.paymentmock.observability.Correlation.current();
        outcomes.schedule(() -> {
            try (var ignored = com.blinkut.paymentmock.observability.Correlation.use(correlation)) {
                settle(fresh);
            }
        }, delay.toMillis(), TimeUnit.MILLISECONDS);
        log.info("payment created payment={} order={} amount={} outcomeInMs={}",
                fresh.paymentId(), orderId, amount, delay.toMillis());
        return new Created(fresh, true);
    }

    public Optional<Payment> byId(String paymentId) {
        return Optional.ofNullable(byId.get(paymentId));
    }

    public Optional<Payment> byOrder(String orderId) {
        return Optional.ofNullable(byOrder.get(orderId));
    }

    /**
     * PENDING → CANCELLED (checkout timed out the order). Idempotent: an already CANCELLED payment is fine.
     *
     * @return the status after the call: CANCELLED, or the outcome that won the race (SUCCEEDED/FAILED/REFUNDED)
     */
    public PaymentStatus cancel(Payment p) {
        p.transition(PaymentStatus.PENDING, PaymentStatus.CANCELLED);
        return p.status();
    }

    /**
     * SUCCEEDED → REFUNDED. Idempotent: an already REFUNDED payment is fine.
     *
     * @return the status after the call; anything but REFUNDED means it could not be refunded
     */
    public PaymentStatus refund(Payment p) {
        if (p.transition(PaymentStatus.SUCCEEDED, PaymentStatus.REFUNDED)) {
            log.info("payment refunded payment={} order={}", p.paymentId(), p.orderId());
        }
        return p.status();
    }

    private void settle(Payment p) {
        boolean fails = ThreadLocalRandom.current().nextDouble() < props.failureRate();
        PaymentStatus outcome = fails ? PaymentStatus.FAILED : PaymentStatus.SUCCEEDED;
        if (!p.transition(PaymentStatus.PENDING, outcome)) {
            log.info("payment outcome skipped payment={} status={}", p.paymentId(), p.status()); // cancelled first
            return;
        }
        String eventId = "evt_" + UUID.randomUUID();
        byte[] body = webhookBody(eventId, outcome, p);
        webhooks.deliver(eventId, body, Duration.ZERO);
        if (ThreadLocalRandom.current().nextDouble() < props.duplicateRate()) {
            // Same event id and body: what a provider does after a lost ack. Checkout must dedupe on eventId.
            webhooks.deliver(eventId, body, Duration.ofMillis(200));
        }
        log.info("payment settled payment={} order={} outcome={}", p.paymentId(), p.orderId(), outcome);
    }

    /**
     * camelCase body (DECISIONS #45). Built by hand: every value is an id we generated, an enum or a
     * number, so nothing needs escaping, and the bytes we sign are exactly the bytes we send.
     */
    static byte[] webhookBody(String eventId, PaymentStatus outcome, Payment p) {
        String type = outcome == PaymentStatus.SUCCEEDED ? "payment.succeeded" : "payment.failed";
        String json = "{\"eventId\":\"" + eventId + "\",\"type\":\"" + type + "\",\"paymentId\":\""
                + p.paymentId() + "\",\"orderId\":\"" + p.orderId() + "\",\"amount\":" + p.amount() + "}";
        return json.getBytes(StandardCharsets.UTF_8);
    }

    private Duration randomDelay() {
        long min = props.delayMin().toMillis();
        long max = props.delayMax().toMillis();
        return Duration.ofMillis(min == max ? min : ThreadLocalRandom.current().nextLong(min, max + 1));
    }

    @Override
    public void destroy() {
        outcomes.shutdownNow();
    }

    /** The order already has a payment for a different amount: a bug in the caller, never retried. */
    public static class AmountMismatchException extends RuntimeException {
        public AmountMismatchException(String orderId, long existing, long requested) {
            super("order " + orderId + " already has a payment of " + existing + ", not " + requested);
        }
    }
}
