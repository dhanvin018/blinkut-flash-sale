package com.blinkut.gateway.routes;

import java.util.function.Function;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.servlet.function.ServerRequest;

/**
 * Sets {@code X-User-Id} from the validated JWT's subject, after removing any value the client sent.
 * Downstream services trust this header (ADR 0001 D2), so a client-supplied one must never pass through:
 * that would let anyone act as any user.
 */
public final class UserHeaderFilter {

    public static final String USER_ID = "X-User-Id";

    private UserHeaderFilter() {}

    public static Function<ServerRequest, ServerRequest> userIdFromToken() {
        return request -> {
            Authentication auth = SecurityContextHolder.getContext().getAuthentication();
            return ServerRequest.from(request)
                    .headers(h -> {
                        // M7: the id the Correlation filter chose for this request goes downstream.
                        String correlation = com.blinkut.gateway.observability.Correlation.current();
                        if (correlation != null) {
                            h.set(com.blinkut.gateway.observability.Correlation.HEADER, correlation);
                        }
                        h.remove(USER_ID);
                        // Only a validated JWT sets a user. On permitAll routes (webhook, eval) Spring puts an
                        // AnonymousAuthenticationToken here, which also says isAuthenticated() == true and is
                        // named "anonymousUser": that must never reach a service as a user id.
                        if (auth instanceof JwtAuthenticationToken jwt && jwt.isAuthenticated()) {
                            h.set(USER_ID, jwt.getName()); // name = sub
                        }
                    })
                    .build();
        };
    }
}
