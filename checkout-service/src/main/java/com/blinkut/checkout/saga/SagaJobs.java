package com.blinkut.checkout.saga;

import com.blinkut.checkout.client.PaymentClient;
import com.blinkut.checkout.client.UpstreamUnavailableException;
import com.blinkut.checkout.order.Order;
import com.blinkut.checkout.order.OrderRepository;
import com.blinkut.checkout.order.OrderStatus;
import com.blinkut.checkout.webhook.PaymentEvent;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import com.blinkut.checkout.observability.Correlation;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The saga's timers (ADR 0003 steps 2, 4, 5). Code by Claude (build mode, 2026-12-23). HTTP calls to the
 * provider happen <b>outside</b> any transaction (no row lock held over the network); each decision is
 * then applied in its own short transaction through the guarded transitions, so a webhook racing a job
 * is safe: whoever commits first wins, the other changes nothing.
 *
 * <p>Single checkout instance today, so no leader election: two runs at once would still be correct
 * (guarded transitions, idempotent provider calls), just wasteful.
 */
@Component
public class SagaJobs {

    private static final Logger log = LoggerFactory.getLogger(SagaJobs.class);
    /** A webhook stored this long ago and still unprocessed was left behind (crash, or the pre-saga placeholder). */
    private static final Duration INBOX_GRACE = Duration.ofSeconds(10);
    /** Leave a new order to the request's own create attempt first (create is idempotent anyway). */
    private static final Duration CREATE_GRACE = Duration.ofSeconds(5);

    private final OrderSaga saga;
    private final OrderRepository orders;
    private final PaymentClient payments;
    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final Duration paymentTimeout;
    private final Duration refundRetry;
    private final Duration paidTimeout;
    private final int batch;

    public SagaJobs(OrderSaga saga, OrderRepository orders, PaymentClient payments, JdbcClient jdbc,
            PlatformTransactionManager txManager,
            @Value("${checkout.saga.payment-timeout:PT2M}") Duration paymentTimeout,
            @Value("${checkout.saga.refund-retry:PT10S}") Duration refundRetry,
            @Value("${checkout.saga.paid-timeout:PT1M}") Duration paidTimeout,
            @Value("${checkout.saga.batch-size:50}") int batch) {
        this.saga = saga;
        this.orders = orders;
        this.payments = payments;
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(txManager);
        this.paymentTimeout = paymentTimeout;
        this.refundRetry = refundRetry;
        this.paidTimeout = paidTimeout;
        this.batch = batch;
    }

    @Scheduled(fixedDelayString = "${checkout.saga.interval:PT5S}")
    void tick() {
        // One method, so the jobs never run at once on the scheduler, and one failure can't stop the others.
        // createMissingPayments before expireOverdue: a payment created late restarts the order's window.
        for (Runnable job : List.<Runnable>of(this::drainInbox, this::createMissingPayments, this::expireOverdue,
                this::resendStalePaid, this::refundPending)) {
            try {
                job.run();
            } catch (RuntimeException e) {
                log.warn("saga job failed: {}", e.toString());
            } finally {
                MDC.remove(Correlation.MDC_KEY); // set per order below
            }
        }
    }

    /**
     * Applies stored webhooks that were never processed. The claim ({@code processed_at IS NULL} →
     * now) and the transition commit together, so each stored event is applied exactly once.
     */
    public int drainInbox() {
        List<String> ids = jdbc.sql("""
                SELECT event_id FROM payment_events
                 WHERE processed_at IS NULL AND received_at < now() - make_interval(secs => :grace)
                 ORDER BY received_at LIMIT :limit
                """)
                .param("grace", INBOX_GRACE.toSeconds()).param("limit", batch)
                .query(String.class).list();
        int applied = 0;
        for (String id : ids) {
            Boolean done = tx.execute(s -> jdbc.sql("""
                    UPDATE payment_events SET processed_at = now()
                     WHERE event_id = :id AND processed_at IS NULL
                    RETURNING order_id, outcome, payment_id
                    """)
                    .param("id", id)
                    .query((rs, n) -> new PaymentEvent(id, rs.getObject("order_id", UUID.class),
                            PaymentEvent.Outcome.valueOf(rs.getString("outcome")), rs.getString("payment_id")))
                    .optional()
                    .map(e -> {
                        apply(e);
                        return true;
                    }).orElse(false));
            if (Boolean.TRUE.equals(done)) {
                applied++;
                log.info("inbox: applied left-behind payment event={}", id);
            }
        }
        return applied;
    }

    /**
     * Retries creating the payment for orders whose request-time attempt failed (provider down at
     * checkout). Without this, a short provider outage silently expires every order taken during it.
     * Create is idempotent on the order id (DECISIONS #50), so retrying every tick can't charge twice.
     * A failure leaves the row untouched, so the order still expires on time if the provider stays down.
     * {@code setPaymentId} bumps {@code updated_at}: the customer gets a full payment window from the
     * moment a payment exists.
     */
    public int createMissingPayments() {
        int created = 0;
        for (Order o : orders.pendingWithoutPayment(CREATE_GRACE, paymentTimeout, batch)) {
            // M7: a timer's work is logged (and its events stamped) with the id of the original checkout.
            MDC.put(Correlation.MDC_KEY, Correlation.accept(o.correlationId()));
            try {
                PaymentClient.Payment p = payments.create(o.id(), o.amount());
                if (orders.setPaymentId(o.id(), p.paymentId())) {
                    created++;
                    log.info("payment created on retry order={} payment={}", o.id(), p.paymentId());
                }
            } catch (UpstreamUnavailableException e) {
                log.warn("payment create retry failed order={} reason={}", o.id(), e.getMessage());
                break; // provider down: don't spend this tick timing out on every order in the batch
            }
        }
        return created;
    }

    /**
     * Every non-final saga state needs a timer. PAID waits on inventory's reply to OrderPaid; if either
     * message is lost, nothing else would ever move the order. Re-send OrderPaid (idempotent on
     * inventory's side) once per {@code paidTimeout} until a reply arrives.
     */
    public int resendStalePaid() {
        int resent = 0;
        for (Order o : orders.staleInStatus(OrderStatus.PAID, paidTimeout, batch)) {
            // M7: a timer's work is logged (and its events stamped) with the id of the original checkout.
            MDC.put(Correlation.MDC_KEY, Correlation.accept(o.correlationId()));
            if (Boolean.TRUE.equals(tx.execute(s -> saga.resendPaid(o.id())))) {
                resent++;
            }
        }
        return resent;
    }

    /**
     * ADR 0003 step 4: a PAYMENT_PENDING order older than the payment timeout. Ask the provider first
     * (the webhook may be lost after all retries): <b>push for speed, pull for correctness</b>.
     */
    public int expireOverdue() {
        int decided = 0;
        for (Order o : orders.staleInStatus(OrderStatus.PAYMENT_PENDING, paymentTimeout, batch)) {
            // M7: a timer's work is logged (and its events stamped) with the id of the original checkout.
            MDC.put(Correlation.MDC_KEY, Correlation.accept(o.correlationId()));
            try {
                if (reconcile(o)) {
                    decided++;
                } else {
                    orders.touch(o.id()); // undecided: to the back of the queue, retried after one timeout
                }
            } catch (UpstreamUnavailableException e) {
                log.warn("reconcile deferred order={} reason={}", o.id(), e.getMessage());
                orders.touch(o.id());
            }
        }
        return decided;
    }

    /** @return true if the order left PAYMENT_PENDING (or was found to have left it) */
    private boolean reconcile(Order o) {
        Optional<PaymentClient.Payment> p = payments.byOrder(o.id());
        if (p.isEmpty()) {
            if (o.paymentId() != null) {
                // We hold a payment id the provider doesn't know: money state unknown (DECISIONS #52).
                // Releasing could lose a paid order; keep it pending and shout. The reservation's own TTL
                // still returns the unit to stock, so this never locks stock forever.
                log.error("reconcile: provider has no payment for order={} payment={}; left pending", o.id(), o.paymentId());
                return false;
            }
            // No payment ever created (all create attempts failed): nothing can be charged. Safe to expire.
            return Boolean.TRUE.equals(tx.execute(s -> saga.expire(o.id())));
        }
        PaymentClient.Payment pay = p.get();
        String status = pay.status();
        if (status.equals("PENDING")) {
            // Cancel first: once CANCELLED, no success can arrive, so expiring can't strand a payment.
            status = payments.cancel(pay.paymentId());
        }
        String finalStatus = status;
        return switch (finalStatus) {
            case "SUCCEEDED" -> applyReconciled(o, pay.paymentId(), PaymentEvent.Outcome.SUCCEEDED);
            case "FAILED" -> applyReconciled(o, pay.paymentId(), PaymentEvent.Outcome.FAILED);
            case "CANCELLED" -> Boolean.TRUE.equals(tx.execute(s -> saga.expire(o.id())));
            default -> {
                log.warn("reconcile: unexpected payment status={} order={}", finalStatus, o.id());
                yield false;
            }
        };
    }

    /**
     * Records the provider's answer as a payment event (id {@code reconcile:<payment>:<outcome>}), so it
     * goes through the same inbox and dedupe as a webhook, then applies it.
     */
    private boolean applyReconciled(Order o, String paymentId, PaymentEvent.Outcome outcome) {
        PaymentEvent e = new PaymentEvent("reconcile:" + paymentId + ":" + outcome, o.id(), outcome, paymentId);
        tx.executeWithoutResult(s -> {
            int fresh = jdbc.sql("""
                    INSERT INTO payment_events (event_id, order_id, outcome, payment_id, raw_body, processed_at)
                    VALUES (:event, :order, :outcome, :payment, '{"source":"reconciliation"}', now())
                    ON CONFLICT (event_id) DO NOTHING
                    """)
                    .param("event", e.eventId()).param("order", e.orderId())
                    .param("outcome", outcome.name()).param("payment", paymentId).update();
            if (fresh == 1) {
                apply(e);
            }
        });
        log.info("reconciled order={} payment={} outcome={}", o.id(), paymentId, outcome);
        return true;
    }

    /** ADR 0003 step 5: refund REFUNDING orders until the provider says REFUNDED (idempotent on its side). */
    public int refundPending() {
        int done = 0;
        for (Order o : orders.staleInStatus(OrderStatus.REFUNDING, Duration.ZERO, batch)) {
            // M7: a timer's work is logged (and its events stamped) with the id of the original checkout.
            MDC.put(Correlation.MDC_KEY, Correlation.accept(o.correlationId()));
            try {
                String paymentId = o.paymentId() != null ? o.paymentId()
                        : payments.byOrder(o.id()).map(PaymentClient.Payment::paymentId).orElse(null);
                String status = paymentId == null ? "NOT_FOUND" : payments.refund(paymentId);
                if (status.equals("REFUNDED")) {
                    tx.executeWithoutResult(s -> saga.refunded(o.id()));
                    done++;
                    continue;
                }
                log.error("refund not possible yet order={} payment={} status={}", o.id(), paymentId, status);
            } catch (UpstreamUnavailableException e) {
                log.warn("refund deferred order={} reason={}", o.id(), e.getMessage());
            }
            // Retry later, behind the others. (Ordered by updated_at; a touch pushes it back by refundRetry.)
            jdbc.sql("UPDATE orders SET updated_at = now() + make_interval(secs => :retry) WHERE id = :id")
                    .param("retry", refundRetry.toSeconds()).param("id", o.id()).update();
        }
        return done;
    }

    private void apply(PaymentEvent e) {
        switch (e.outcome()) {
            case SUCCEEDED -> saga.paymentSucceeded(e.orderId(), e.paymentId());
            case FAILED -> saga.paymentFailed(e.orderId(), e.paymentId());
        }
    }
}
