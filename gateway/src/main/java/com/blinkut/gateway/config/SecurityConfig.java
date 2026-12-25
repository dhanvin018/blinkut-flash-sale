package com.blinkut.gateway.config;

import jakarta.servlet.DispatcherType;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;

/**
 * The gateway is the only published service, so this is the client ↔ system auth boundary (ADR 0001 D2):
 * a valid Bearer JWT for every {@code /api/**} route, except the brief's eval hook (which only exists
 * when EVAL_HOOKS_ENABLED=true) and the payment webhook (signed instead, verified by checkout). Anything not listed is denied (default deny).
 */
@Configuration
class SecurityConfig {

    @Bean
    SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
        return http
                .csrf(csrf -> csrf.disable()) // stateless Bearer tokens, no cookies: CSRF doesn't apply
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth
                        // Errors (e.g. a 400 from validation) are rendered by an internal ERROR dispatch to
                        // /error; without this the default deny turns every error into a 401.
                        .dispatcherTypeMatchers(DispatcherType.ERROR).permitAll()
                        .requestMatchers("/actuator/health", "/actuator/health/**", "/actuator/info").permitAll()
                        // Prometheus scrapes this on the compose network; Caddy answers 404 for it outside.
                        .requestMatchers(HttpMethod.GET, "/actuator/prometheus").permitAll()
                        .requestMatchers(HttpMethod.POST, "/api/eval/setup", "/api/eval/stores").permitAll()
                        // The payment provider has no JWT: it authenticates with X-Signature, which
                        // checkout verifies (DECISIONS #46). Unsigned calls die there with 401.
                        .requestMatchers(HttpMethod.POST, "/api/payments/webhook").permitAll()
                        // Browsing the catalog needs no login: it is public product data, and keeping it
                        // token-free lets it be cached by anyone (DECISIONS #91).
                        .requestMatchers(HttpMethod.GET, "/api/stores/*/products").permitAll()
                        .requestMatchers("/api/**").authenticated()
                        .anyRequest().denyAll())
                .oauth2ResourceServer(rs -> rs.jwt(Customizer.withDefaults()))
                .httpBasic(b -> b.disable())
                .formLogin(f -> f.disable())
                .build();
    }
}
