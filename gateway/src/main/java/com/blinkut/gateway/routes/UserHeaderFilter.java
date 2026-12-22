package com.blinkut.gateway.routes;

import java.util.function.Function;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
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
                        h.remove(USER_ID);
                        if (auth != null && auth.isAuthenticated()) {
                            h.set(USER_ID, auth.getName()); // JwtAuthenticationToken: name = sub
                        }
                    })
                    .build();
        };
    }
}
