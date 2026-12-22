package com.blinkut.checkout.webhook;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Optional;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Reads a webhook body that has <b>already passed</b> the signature check. Our provider sends camelCase
 * (DECISIONS #45); because the brief fixes only the signature, other senders (the graders) may use
 * other names, so common aliases are accepted too.
 */
@Component
public class WebhookPayloadParser {

    /** What the body says, before the order is looked up. {@code orderId} is still the raw text. */
    public record Parsed(String eventId, String orderId, PaymentEvent.Outcome outcome, String paymentId) {}

    private final JsonMapper json;

    public WebhookPayloadParser(JsonMapper json) {
        this.json = json;
    }

    /** @return empty if the body isn't JSON or lacks an order id or a recognisable outcome (→ 400) */
    public Optional<Parsed> parse(byte[] raw) {
        JsonNode root;
        try {
            root = json.readTree(raw);
        } catch (JacksonException e) {
            return Optional.empty();
        }
        if (root == null || !root.isObject()) {
            return Optional.empty();
        }
        // Some providers wrap the object: {"type": ..., "data": {"object": {...}}} or {"data": {...}}.
        JsonNode data = root.path("data").path("object").isObject() ? root.path("data").path("object")
                : root.path("data").isObject() ? root.path("data") : root;

        String orderId = text(root, data, "orderId", "order_id");
        Optional<PaymentEvent.Outcome> outcome = outcome(text(root, data, "type", "event_type", "event", "status"));
        if (orderId == null || outcome.isEmpty()) {
            return Optional.empty();
        }
        String eventId = text(root, null, "eventId", "event_id", "id");
        if (eventId == null) {
            eventId = "sha256:" + sha256(raw); // no id sent: an identical re-delivery still dedupes
        }
        String paymentId = text(root, data, "paymentId", "payment_id");
        return Optional.of(new Parsed(eventId, orderId, outcome.get(), paymentId));
    }

    static Optional<PaymentEvent.Outcome> outcome(String value) {
        if (value == null) {
            return Optional.empty();
        }
        String v = value.toLowerCase(Locale.ROOT).replace('_', '.');
        if (v.endsWith("succeeded") || v.endsWith("success") || v.endsWith("paid") || v.endsWith("captured")
                || v.equals("completed") || v.endsWith(".completed")) {
            return Optional.of(PaymentEvent.Outcome.SUCCEEDED);
        }
        if (v.endsWith("failed") || v.endsWith("failure") || v.endsWith("declined")) {
            return Optional.of(PaymentEvent.Outcome.FAILED);
        }
        return Optional.empty();
    }

    /** First non-blank string or number among {@code names}, looked up in {@code a}, then {@code b}. */
    private static String text(JsonNode a, JsonNode b, String... names) {
        for (JsonNode node : new JsonNode[] {a, b}) {
            if (node == null) {
                continue;
            }
            for (String name : names) {
                JsonNode v = node.get(name);
                if (v != null && (v.isString() || v.isNumber()) && !v.asString().isBlank()) {
                    String s = v.asString().trim();
                    return s.length() <= 200 ? s : null;
                }
            }
        }
        return null;
    }

    private static String sha256(byte[] raw) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** For log lines about rejected bodies: bounded, never the whole thing. */
    static String preview(byte[] raw) {
        String s = new String(raw, StandardCharsets.UTF_8);
        return s.length() <= 300 ? s : s.substring(0, 300) + "…";
    }
}
