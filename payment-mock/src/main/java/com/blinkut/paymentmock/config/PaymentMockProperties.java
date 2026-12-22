package com.blinkut.paymentmock.config;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.net.URI;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * How hard the mock provider is on checkout (ADR 0003 D4). All values are env vars so tests and the
 * load test can change them. A blank secret stops the app at startup instead of signing with "".
 *
 * @param webhookUrl where webhooks are POSTed (checkout's webhook endpoint, on the internal network)
 * @param webhookSecret the shared HMAC secret (env {@code PAYMENT_WEBHOOK_SECRET}; never a literal)
 * @param delayMin shortest time from "payment created" to "outcome known"
 * @param delayMax longest such time
 * @param failureRate share of payments that fail (0..1)
 * @param duplicateRate share of webhooks delivered twice (0..1)
 * @param maxAttempts delivery attempts per webhook, first one included
 * @param backoffBase wait before the first retry; doubles after each failed attempt, plus jitter
 * @param requestTimeout per-attempt HTTP timeout
 */
@Validated
@ConfigurationProperties("payment-mock")
public record PaymentMockProperties(
        @NotNull URI webhookUrl,
        @NotBlank String webhookSecret,
        @NotNull Duration delayMin,
        @NotNull Duration delayMax,
        @DecimalMin("0.0") @DecimalMax("1.0") double failureRate,
        @DecimalMin("0.0") @DecimalMax("1.0") double duplicateRate,
        @Min(1) int maxAttempts,
        @NotNull Duration backoffBase,
        @NotNull Duration requestTimeout) {

    public PaymentMockProperties {
        if (delayMin != null && delayMax != null && delayMax.compareTo(delayMin) < 0) {
            throw new IllegalArgumentException("payment-mock.delay-max must be >= delay-min");
        }
    }
}
