package com.blinkut.checkout.client;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

/**
 * The one synchronous call checkout makes to inventory (ADR 0003): a read-only "is this reservation
 * live, and whose is it?". Confirm and release go through events, never through here.
 */
@Component
public class InventoryClient {

    public record Reservation(
            @JsonProperty("reservation_id") UUID reservationId,
            @JsonProperty("user_id") String userId,
            @JsonProperty("store_id") String storeId,
            @JsonProperty("product_id") String productId,
            int qty,
            String status,
            boolean live) {}

    private final RestClient http;

    public InventoryClient(@Value("${services.inventory-url}") String baseUrl,
            @Value("${services.timeout:PT2S}") Duration timeout) {
        SimpleClientHttpRequestFactory f = new SimpleClientHttpRequestFactory();
        f.setConnectTimeout(timeout);
        f.setReadTimeout(timeout);
        this.http = RestClient.builder().baseUrl(baseUrl).requestFactory(f)
                .requestInterceptor(com.blinkut.checkout.observability.Correlation.propagate()).build();
    }

    /** @return the reservation, or empty if inventory has no such id */
    public Optional<Reservation> reservation(UUID id) {
        try {
            return http.get().uri("/internal/reservations/{id}", id)
                    .exchange((req, res) -> {
                        if (res.getStatusCode().value() == HttpStatus.NOT_FOUND.value()) {
                            return Optional.<Reservation>empty();
                        }
                        if (!res.getStatusCode().is2xxSuccessful()) {
                            throw new UpstreamUnavailableException("inventory answered " + res.getStatusCode(), null);
                        }
                        return Optional.ofNullable(res.bodyTo(Reservation.class));
                    });
        } catch (RestClientException e) {
            throw new UpstreamUnavailableException("inventory unreachable", e);
        }
    }
}
