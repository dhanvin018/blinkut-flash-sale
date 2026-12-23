package com.blinkut.checkout.client;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

/**
 * The payment provider (payment-mock). Create is idempotent on the order id (DECISIONS #50), so a
 * retried call can never charge twice; that is what makes retrying here safe.
 */
@Component
public class PaymentClient {

    public record Payment(@JsonProperty("paymentId") String paymentId, String status) {}

    private final RestClient http;

    public PaymentClient(@Value("${services.payment-url}") String baseUrl,
            @Value("${services.timeout:PT2S}") Duration timeout) {
        SimpleClientHttpRequestFactory f = new SimpleClientHttpRequestFactory();
        f.setConnectTimeout(timeout);
        f.setReadTimeout(timeout);
        this.http = RestClient.builder().baseUrl(baseUrl).requestFactory(f)
                .requestInterceptor(com.blinkut.checkout.observability.Correlation.propagate()).build();
    }

    /** Creates (or, for a retry, returns) the payment for {@code orderId}. */
    public Payment create(UUID orderId, long amount) {
        try {
            return http.post().uri("/internal/payments")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("orderId", orderId.toString(), "amount", amount))
                    .exchange((req, res) -> {
                        if (!res.getStatusCode().is2xxSuccessful()) {
                            throw new UpstreamUnavailableException("payment provider answered " + res.getStatusCode(), null);
                        }
                        return res.bodyTo(Payment.class);
                    });
        } catch (RestClientException e) {
            throw new UpstreamUnavailableException("payment provider unreachable", e);
        }
    }

    /**
     * Reconciliation (ADR 0003 step 4): the provider's view of the order's payment. By order id, because
     * the payment id may never have reached us.
     *
     * @return empty if the provider has no payment for this order
     */
    public Optional<Payment> byOrder(UUID orderId) {
        try {
            return http.get().uri("/internal/payments/by-order/{id}", orderId)
                    .exchange((req, res) -> {
                        if (res.getStatusCode().value() == HttpStatus.NOT_FOUND.value()) {
                            return Optional.<Payment>empty();
                        }
                        if (!res.getStatusCode().is2xxSuccessful()) {
                            throw new UpstreamUnavailableException("payment provider answered " + res.getStatusCode(), null);
                        }
                        return Optional.ofNullable(res.bodyTo(Payment.class));
                    });
        } catch (RestClientException e) {
            throw new UpstreamUnavailableException("payment provider unreachable", e);
        }
    }

    /**
     * PENDING → CANCELLED, so a success can no longer arrive for an order we are about to expire.
     *
     * @return the payment's status after the call: CANCELLED, or the outcome that won the race (409)
     */
    public String cancel(String paymentId) {
        return command(paymentId, "cancel");
    }

    /** SUCCEEDED → REFUNDED (idempotent). @return the status after the call: REFUNDED, or why not (409) */
    public String refund(String paymentId) {
        return command(paymentId, "refund");
    }

    private String command(String paymentId, String action) {
        try {
            return http.post().uri("/internal/payments/{id}/" + action, paymentId)
                    .exchange((req, res) -> {
                        int code = res.getStatusCode().value();
                        if (code == 200 || code == 409) { // 409 carries the current status in the body
                            Payment p = res.bodyTo(Payment.class);
                            return p == null ? "UNKNOWN" : p.status();
                        }
                        if (code == 404) {
                            return "NOT_FOUND";
                        }
                        throw new UpstreamUnavailableException("payment provider answered " + res.getStatusCode(), null);
                    });
        } catch (RestClientException e) {
            throw new UpstreamUnavailableException("payment provider unreachable", e);
        }
    }
}
