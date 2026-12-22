package com.blinkut.checkout.webhook;

import java.util.UUID;

/**
 * A verified, deduplicated payment webhook, as stored in {@code payment_events}.
 *
 * @param eventId the provider's event id, or {@code sha256:<hex of the raw body>} when it sent none
 * @param paymentId may be null if the sender didn't include it
 */
public record PaymentEvent(String eventId, UUID orderId, Outcome outcome, String paymentId) {

    public enum Outcome {
        SUCCEEDED,
        FAILED
    }
}
