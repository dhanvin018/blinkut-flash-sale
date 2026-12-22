package com.blinkut.checkout.client;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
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
        this.http = RestClient.builder().baseUrl(baseUrl).requestFactory(f).build();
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
}
