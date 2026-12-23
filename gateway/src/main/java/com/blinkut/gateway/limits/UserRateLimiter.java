package com.blinkut.gateway.limits;

import io.micrometer.core.instrument.MeterRegistry;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.function.HandlerFilterFunction;
import org.springframework.web.servlet.function.ServerResponse;

/**
 * Per-user rate limit on the write paths (M5, ADR 0005 §1): a token bucket per JWT subject. Refills
 * {@code rate} tokens per second up to {@code burst}; an empty bucket → 429 + Retry-After, before the
 * request reaches a service. Stops one client (a bot, a stuck retry loop) from taking the line from
 * everyone else; the crowd as a whole is handled by inventory's waiting room.
 *
 * <p>In memory: one gateway instance on one VM. With several instances, each would allow
 * {@code rate} per user (N × the intended limit): that needs Redis (OPTIMIZATIONS O18).
 */
@Component
public class UserRateLimiter {

    private static final class Bucket {
        double tokens;
        long lastRefillNanos;
        long lastUsedNanos;

        Bucket(double tokens, long now) {
            this.tokens = tokens;
            this.lastRefillNanos = now;
            this.lastUsedNanos = now;
        }
    }

    private final Map<String, Bucket> buckets = new ConcurrentHashMap<>();
    private final double ratePerSecond;
    private final double burst;
    private final MeterRegistry meters;

    public UserRateLimiter(@Value("${gateway.rate-limit.per-user-rate:5}") double ratePerSecond,
            @Value("${gateway.rate-limit.per-user-burst:10}") double burst, MeterRegistry meters) {
        this.ratePerSecond = ratePerSecond;
        this.burst = burst;
        this.meters = meters;
    }

    /** @return 0 if allowed, else the seconds until one token is back (Retry-After) */
    long tryTake(String user) {
        long now = System.nanoTime();
        Bucket b = buckets.computeIfAbsent(user, u -> new Bucket(burst, now));
        synchronized (b) {
            double elapsed = (now - b.lastRefillNanos) / 1e9;
            b.tokens = Math.min(burst, b.tokens + elapsed * ratePerSecond);
            b.lastRefillNanos = now;
            b.lastUsedNanos = now;
            if (b.tokens >= 1) {
                b.tokens -= 1;
                return 0;
            }
            return (long) Math.max(1, Math.ceil((1 - b.tokens) / ratePerSecond));
        }
    }

    /** Route filter: only for authenticated routes (the subject is the key). */
    public HandlerFilterFunction<ServerResponse, ServerResponse> filter(String route) {
        return (request, next) -> {
            if (!(SecurityContextHolder.getContext().getAuthentication() instanceof JwtAuthenticationToken jwt)) {
                return next.handle(request); // unauthenticated requests are refused by security anyway
            }
            long retryAfter = tryTake(jwt.getName());
            if (retryAfter == 0) {
                return next.handle(request);
            }
            meters.counter("gateway.rate_limited", "route", route).increment();
            return ServerResponse.status(HttpStatus.TOO_MANY_REQUESTS)
                    .header(HttpHeaders.RETRY_AFTER, String.valueOf(retryAfter))
                    .body(Map.of("error", "rate_limited", "retry_after_seconds", retryAfter));
        };
    }

    /** Forget users idle for a minute, so the map doesn't grow with every user ever seen. */
    @Scheduled(fixedDelay = 60, timeUnit = TimeUnit.SECONDS)
    void evictIdle() {
        long cutoff = System.nanoTime() - TimeUnit.MINUTES.toNanos(1);
        buckets.entrySet().removeIf(e -> {
            synchronized (e.getValue()) {
                return e.getValue().lastUsedNanos - cutoff < 0;
            }
        });
    }
}
