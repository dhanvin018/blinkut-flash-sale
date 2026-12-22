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
}
