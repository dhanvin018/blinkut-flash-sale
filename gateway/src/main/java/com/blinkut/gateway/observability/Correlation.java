package com.blinkut.gateway.observability;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.client.ClientHttpRequestInterceptor;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Correlation IDs (M7, DECISIONS #100). Every log line carries {@code correlation_id} (structured logs
 * print the MDC), every outgoing HTTP call and every event carries it on, so one search finds a request
 * across all services. Copied per service on purpose (DECISIONS #62).
 */
public final class Correlation {

    public static final String HEADER = "X-Correlation-Id";
    public static final String MDC_KEY = "correlation_id";
    /** Accept a caller's id only if it is short and plain: it ends up in logs and events. */
    private static final Pattern SAFE = Pattern.compile("[A-Za-z0-9._:-]{1,64}");

    private Correlation() {}

    public static String current() {
        return MDC.get(MDC_KEY);
    }

    /** A caller's id if it is safe, else a new one. */
    public static String accept(String candidate) {
        return candidate != null && SAFE.matcher(candidate).matches() ? candidate : UUID.randomUUID().toString();
    }

    /** Sets the id for a block of work (a scheduled job's item, a consumed event); restores the old one. */
    public static MDC.MDCCloseable use(String id) {
        return MDC.putCloseable(MDC_KEY, id == null ? UUID.randomUUID().toString() : id);
    }

    /** For RestClient: sends the current id to the next service. */
    public static ClientHttpRequestInterceptor propagate() {
        return (request, body, execution) -> {
            String id = current();
            if (id != null) {
                request.getHeaders().set(HEADER, id);
            }
            return execution.execute(request, body);
        };
    }

    /** Incoming HTTP: take the caller's id (gateway, payment provider) or start a new one. */
    @Component
    @Order(Ordered.HIGHEST_PRECEDENCE)
    public static class Filter extends OncePerRequestFilter {
        @Override
        protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                FilterChain chain) throws ServletException, IOException {
            String id = accept(request.getHeader(HEADER));
            // Gateway only: the proxied service echoes the id in its response; setting it here too would
            // send the header twice. Answers the gateway makes itself (401, 429) carry no header.
            try (MDC.MDCCloseable ignored = MDC.putCloseable(MDC_KEY, id)) {
                chain.doFilter(request, response);
            }
        }
    }
}
