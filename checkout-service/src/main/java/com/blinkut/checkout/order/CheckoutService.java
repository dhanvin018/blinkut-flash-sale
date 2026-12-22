package com.blinkut.checkout.order;

import com.blinkut.checkout.client.InventoryClient;
import com.blinkut.checkout.client.PaymentClient;
import com.blinkut.checkout.client.UpstreamUnavailableException;
import com.blinkut.checkout.idempotency.IdempotencyStore;
import com.blinkut.checkout.idempotency.IdempotencyStore.Begin;
import com.blinkut.checkout.web.JsonReply;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/**
 * POST /api/checkout (ADR 0003 step 1). Plumbing by Claude (build mode, 2026-12-23); the saga's state
 * transitions after PAYMENT_PENDING are Dhanvin's (backlog item 6).
 *
 * <pre>
 * 1. claim the Idempotency-Key                         (own autocommit: visible to a retry at once)
 * 2. ask inventory: is the reservation live and mine?  (outside any transaction: no lock held over HTTP)
 * 3. one transaction: order (one per reservation) + outbox OrderCreated + key COMPLETED with the reply
 * 4. after commit: create the payment (idempotent on the order id, so retrying it is safe)
 * </pre>
 */
@Service
public class CheckoutService {

    private static final Logger log = LoggerFactory.getLogger(CheckoutService.class);

    private final IdempotencyStore keys;
    private final InventoryClient inventory;
    private final PaymentClient payments;
    private final OrderRepository orders;
    private final Outbox outbox;
    private final JsonMapper json;
    private final TransactionTemplate tx;
    private final long unitPrice;

    public CheckoutService(IdempotencyStore keys, InventoryClient inventory, PaymentClient payments,
            OrderRepository orders, Outbox outbox, JsonMapper json, PlatformTransactionManager txManager,
            @Value("${checkout.unit-price:49900}") long unitPrice) {
        this.keys = keys;
        this.inventory = inventory;
        this.payments = payments;
        this.orders = orders;
        this.outbox = outbox;
        this.json = json;
        this.tx = new TransactionTemplate(txManager);
        this.unitPrice = unitPrice;
    }

    public JsonReply checkout(String userId, String idempotencyKey, UUID reservationId) {
        return switch (keys.begin(userId, idempotencyKey, requestHash(reservationId))) {
            case Begin.Replay(int status, String body) -> new JsonReply(status, body);
            case Begin.Mismatch() -> error(422, "idempotency_key_reused");
            case Begin.InProgress() -> error(409, "request_in_progress");
            case Begin.Owned() -> {
                try {
                    yield createOrder(userId, idempotencyKey, reservationId);
                } catch (UpstreamUnavailableException e) {
                    keys.abandon(userId, idempotencyKey); // transient: let the retry do the work
                    log.warn("checkout deferred reservation={} reason={}", reservationId, e.getMessage());
                    yield error(503, "dependency_unavailable");
                } catch (RuntimeException e) {
                    keys.abandon(userId, idempotencyKey);
                    throw e;
                }
            }
        };
    }

    private JsonReply createOrder(String userId, String key, UUID reservationId) {
        Optional<InventoryClient.Reservation> found = inventory.reservation(reservationId);
        // Someone else's reservation looks exactly like a missing one (no id probing).
        if (found.isEmpty() || !found.get().userId().equals(userId)) {
            return completeAlone(userId, key, error(404, "reservation_not_found"));
        }
        InventoryClient.Reservation r = found.get();
        if (!r.live()) {
            return completeAlone(userId, key, error(409, "reservation_not_held"));
        }

        Order candidate = new Order(UUID.randomUUID(), userId, reservationId, r.storeId(), r.productId(),
                r.qty(), r.qty() * unitPrice, OrderStatus.PAYMENT_PENDING, null, null);
        record Created(Order order, JsonReply reply) {}
        Created created = tx.execute(status -> {
            Optional<Order> inserted = orders.insertIfAbsent(candidate);
            // Same reservation, another key: hand back the existing order (one order per reservation).
            Order order = inserted.orElseGet(() -> orders.findByReservation(reservationId).orElseThrow());
            if (inserted.isPresent()) {
                outbox.append(Outbox.ORDER_EVENTS, order.id().toString(), "OrderCreated", Map.of(
                        "order_id", order.id(), "user_id", userId, "reservation_id", reservationId,
                        "store_id", order.storeId(), "product_id", order.productId(),
                        "qty", order.qty(), "amount", order.amount()));
            }
            JsonReply reply = new JsonReply(inserted.isPresent() ? 201 : 200, render(order));
            keys.complete(userId, key, reply.status(), reply.body());
            return new Created(order, reply);
        });

        ensurePayment(created.order());
        return created.reply();
    }

    /**
     * Asks the provider for the payment. A failure here is not an error for the client: the order is
     * stored and PAYMENT_PENDING; the saga's timeout job reconciles it (ADR 0003 step 4).
     */
    private void ensurePayment(Order order) {
        if (order.paymentId() != null || order.status() != OrderStatus.PAYMENT_PENDING) {
            return;
        }
        for (int attempt = 1; attempt <= 3; attempt++) {
            try {
                PaymentClient.Payment p = payments.create(order.id(), order.amount());
                orders.setPaymentId(order.id(), p.paymentId());
                return;
            } catch (UpstreamUnavailableException e) {
                log.warn("payment create failed order={} attempt={} reason={}", order.id(), attempt, e.getMessage());
                sleep(100L * attempt);
            }
        }
    }

    private JsonReply completeAlone(String userId, String key, JsonReply reply) {
        tx.executeWithoutResult(s -> keys.complete(userId, key, reply.status(), reply.body()));
        return reply;
    }

    /** The public order JSON (snake_case, like the rest of the brief's API). */
    public String render(Order o) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", o.id());
        m.put("status", o.status().name());
        m.put("reservation_id", o.reservationId());
        m.put("store_id", o.storeId());
        m.put("product_id", o.productId());
        m.put("qty", o.qty());
        m.put("amount", o.amount());
        return json.writeValueAsString(m);
    }

    private JsonReply error(int status, String code) {
        return new JsonReply(status, json.writeValueAsString(Map.of("error", code)));
    }

    /** Same key + same request ⇔ same hash. Canonical form, so JSON whitespace doesn't matter. */
    private static String requestHash(UUID reservationId) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256")
                    .digest(("reservation_id=" + reservationId).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(d);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
