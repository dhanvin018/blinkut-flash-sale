package com.blinkut.checkout.webhook;

import com.blinkut.checkout.order.OrderRepository;
import com.blinkut.checkout.saga.PaymentEventHandler;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/**
 * {@code POST /api/payments/webhook} (brief; ADR 0003 step 2; DECISIONS #45-#47). Order matters:
 * <ol>
 *   <li>signature over the raw bytes, before anything is parsed → 401</li>
 *   <li>body shape → 400 (logged, bounded preview, so a format mismatch is visible)</li>
 *   <li>order exists → 404 (DECISIONS #47)</li>
 *   <li>one transaction: insert into {@code payment_events} ON CONFLICT DO NOTHING (dedupe on event id);
 *       only a new event reaches the saga, in the same transaction → 200</li>
 * </ol>
 * A duplicate answers 200 too, so the provider stops retrying.
 */
@RestController
public class PaymentWebhookController {

    private static final Logger log = LoggerFactory.getLogger(PaymentWebhookController.class);
    static final int MAX_BODY_BYTES = 64 * 1024;

    private final SignatureVerifier verifier;
    private final WebhookPayloadParser parser;
    private final OrderRepository orders;
    private final PaymentEventHandler saga;
    private final JdbcClient jdbc;
    private final TransactionTemplate tx;

    public PaymentWebhookController(SignatureVerifier verifier, WebhookPayloadParser parser,
            OrderRepository orders, PaymentEventHandler saga, JdbcClient jdbc, PlatformTransactionManager txManager) {
        this.verifier = verifier;
        this.parser = parser;
        this.orders = orders;
        this.saga = saga;
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(txManager);
    }

    // byte[]: Spring hands over the body untouched. Any object type would be parsed first, and the
    // HMAC must be computed over exactly what was sent.
    @PostMapping("/api/payments/webhook")
    public ResponseEntity<String> receive(
            @RequestHeader(value = "X-Signature", required = false) String signature,
            @RequestBody(required = false) byte[] body) {
        byte[] raw = body == null ? new byte[0] : body;
        if (raw.length > MAX_BODY_BYTES) {
            return reply(413, "{\"error\":\"payload_too_large\"}");
        }
        if (!verifier.verify(signature, raw)) {
            log.warn("webhook rejected: bad signature present={} bytes={}", signature != null, raw.length);
            return reply(401, "{\"error\":\"invalid_signature\"}");
        }
        Optional<WebhookPayloadParser.Parsed> parsed = parser.parse(raw);
        if (parsed.isEmpty()) {
            log.warn("webhook rejected: unrecognised body {}", WebhookPayloadParser.preview(raw));
            return reply(400, "{\"error\":\"unrecognised_payload\"}");
        }
        WebhookPayloadParser.Parsed p = parsed.get();
        Optional<UUID> orderId = uuid(p.orderId());
        if (orderId.isEmpty() || orders.findById(orderId.get()).isEmpty()) {
            log.warn("webhook for unknown order={} event={}", p.orderId(), p.eventId());
            return reply(404, "{\"error\":\"unknown_order\"}");
        }

        PaymentEvent event = new PaymentEvent(p.eventId(), orderId.get(), p.outcome(), p.paymentId());
        boolean fresh = Boolean.TRUE.equals(tx.execute(status -> {
            int inserted = jdbc.sql("""
                    INSERT INTO payment_events (event_id, order_id, outcome, payment_id, raw_body)
                    VALUES (:event, :order, :outcome, :payment, :raw)
                    ON CONFLICT (event_id) DO NOTHING
                    """)
                    .param("event", event.eventId())
                    .param("order", event.orderId())
                    .param("outcome", event.outcome().name())
                    .param("payment", event.paymentId())
                    .param("raw", new String(raw, StandardCharsets.UTF_8))
                    .update();
            if (inserted == 1) {
                saga.onPaymentEvent(event);
            }
            return inserted == 1;
        }));
        log.info("webhook accepted event={} order={} outcome={} duplicate={}",
                event.eventId(), event.orderId(), event.outcome(), !fresh);
        return reply(200, "{\"received\":true,\"duplicate\":" + !fresh + "}");
    }

    private static Optional<UUID> uuid(String s) {
        try {
            return Optional.of(UUID.fromString(s));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    private static ResponseEntity<String> reply(int status, String json) {
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON).body(json);
    }
}
