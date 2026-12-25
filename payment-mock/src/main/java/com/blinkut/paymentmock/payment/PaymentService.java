package com.blinkut.paymentmock.payment;

import com.blinkut.paymentmock.config.PaymentMockProperties;
import com.blinkut.paymentmock.observability.Correlation;
import com.blinkut.paymentmock.webhook.WebhookSender;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * The mock provider (ADR 0003 D4). A payment is created PENDING; after a random delay its outcome is
 * drawn (fail with {@code failureRate}) and a signed webhook is sent, twice with {@code duplicateRate}.
 * Every change is a guarded {@link PaymentRepository#transition}, so cancel vs outcome and repeated
 * refunds each have exactly one winner.
 *
 * <p>Payments live in Postgres and so does "when is the outcome due", so a restart loses neither: the
 * settle job picks up whatever came due meanwhile (O7, DECISIONS #119, #120).
 */
@Service
public class PaymentService {

    private static final Logger log = LoggerFactory.getLogger(PaymentService.class);
    private static final int BATCH = 200;

    private final PaymentMockProperties props;
    private final PaymentRepository payments;
    private final WebhookSender webhooks;
    private final Clock clock;

    public PaymentService(PaymentMockProperties props, PaymentRepository payments, WebhookSender webhooks, Clock clock) {
        this.props = props;
        this.payments = payments;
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
        Instant now = clock.instant();
        Duration delay = randomDelay();
        boolean isNew = payments.insert("pay_" + UUID.randomUUID(), orderId, amount, now, now.plus(delay),
                Correlation.current());
        Payment p = payments.byOrder(orderId).orElseThrow(); // never deleted, so it is there either way
        if (p.amount() != amount) {
            throw new AmountMismatchException(orderId, p.amount(), amount);
        }
        if (isNew) {
            log.info("payment created payment={} order={} amount={} outcomeInMs={}",
                    p.paymentId(), orderId, amount, delay.toMillis());
        }
        return new Created(p, isNew);
    }

    public Optional<Payment> byId(String paymentId) {
        return payments.byId(paymentId);
    }

    public Optional<Payment> byOrder(String orderId) {
        return payments.byOrder(orderId);
    }

    /**
     * PENDING → CANCELLED (checkout timed out the order). Idempotent: an already CANCELLED payment is fine.
     *
     * @return the payment after the call: CANCELLED, or with the outcome that won the race; empty if unknown
     */
    public Optional<Payment> cancel(String paymentId) {
        payments.transition(paymentId, PaymentStatus.PENDING, PaymentStatus.CANCELLED);
        return payments.byId(paymentId);
    }

    /**
     * SUCCEEDED → REFUNDED. Idempotent: an already REFUNDED payment is fine.
     *
     * @return the payment after the call; any status but REFUNDED means it could not be refunded; empty if unknown
     */
    public Optional<Payment> refund(String paymentId) {
        if (payments.transition(paymentId, PaymentStatus.SUCCEEDED, PaymentStatus.REFUNDED)) {
            log.info("payment refunded payment={}", paymentId);
        }
        return payments.byId(paymentId);
    }

    /** Draws the outcome of every payment that is due. A database blip just delays them to a later run. */
    @Scheduled(fixedDelayString = "${payment-mock.settle-interval:PT0.1S}")
    void settleDue() {
        for (Payment p : payments.due(clock.instant(), BATCH)) {
            // Runs on a timer: carry the creating request's correlation id into the logs and the webhook (M7).
            try (var ignored = Correlation.use(p.correlationId())) {
                settle(p);
            }
        }
    }

    private void settle(Payment p) {
        boolean fails = ThreadLocalRandom.current().nextDouble() < props.failureRate();
        PaymentStatus outcome = fails ? PaymentStatus.FAILED : PaymentStatus.SUCCEEDED;
        if (!payments.transition(p.paymentId(), PaymentStatus.PENDING, outcome)) {
            log.info("payment outcome skipped payment={}", p.paymentId()); // cancelled first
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

    /** The order already has a payment for a different amount: a bug in the caller, never retried. */
    public static class AmountMismatchException extends RuntimeException {
        public AmountMismatchException(String orderId, long existing, long requested) {
            super("order " + orderId + " already has a payment of " + existing + ", not " + requested);
        }
    }
}
