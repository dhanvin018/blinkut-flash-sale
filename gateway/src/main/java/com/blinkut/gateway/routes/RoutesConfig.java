package com.blinkut.gateway.routes;

import static org.springframework.cloud.gateway.server.mvc.filter.BeforeFilterFunctions.uri;
import static org.springframework.cloud.gateway.server.mvc.handler.GatewayRouterFunctions.route;
import static org.springframework.cloud.gateway.server.mvc.handler.HandlerFunctions.http;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.function.RouterFunction;
import org.springframework.web.servlet.function.ServerResponse;

/** Public API → internal services. Only routes listed here are reachable; auth is in SecurityConfig. */
@Configuration
class RoutesConfig {

    @Bean
    RouterFunction<ServerResponse> inventoryRoutes(@Value("${services.inventory-url}") String inventoryUrl) {
        return route("inventory-reserve")
                .POST("/api/cart/reserve", http())
                .before(uri(inventoryUrl))
                .before(UserHeaderFilter.userIdFromToken())
                .build();
    }

    /** Catalog read model (M4): public, read-only. A client-sent X-User-Id is stripped like everywhere. */
    @Bean
    RouterFunction<ServerResponse> catalogRoutes(@Value("${services.catalog-url}") String catalogUrl) {
        return route("catalog")
                .GET("/api/stores/{storeId}/products", http())
                .before(uri(catalogUrl))
                .before(UserHeaderFilter.userIdFromToken())
                .build();
    }

    /**
     * Checkout (ADR 0003). {@code Idempotency-Key} passes through untouched. The webhook route keeps the
     * body byte-for-byte (the HMAC covers the raw bytes) and still strips a client-sent X-User-Id;
     * with no token, none is set.
     */
    @Bean
    RouterFunction<ServerResponse> checkoutRoutes(@Value("${services.checkout-url}") String checkoutUrl) {
        return route("checkout")
                .POST("/api/checkout", http())
                .GET("/api/orders/{id}", http())
                .POST("/api/payments/webhook", http())
                .before(uri(checkoutUrl))
                .before(UserHeaderFilter.userIdFromToken())
                .build();
    }
}
