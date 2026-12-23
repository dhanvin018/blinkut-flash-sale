package com.blinkut.inventory.saga;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.listener.CommonErrorHandler;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.util.backoff.ExponentialBackOff;
import tools.jackson.core.JacksonException;

/**
 * What a failing listener does (Spring Boot wires this bean into every listener container).
 *
 * <p>A saga event must not be dropped because the database blipped: retry with backoff (0.5 s doubling
 * to 10 s, for up to 5 minutes) while the partition waits, which keeps per-order order. A malformed event
 * can never succeed, so it is logged and skipped at once (no DLQ yet: ADR 0004 stretch). Same as
 * checkout's copy (DECISIONS #70).
 */
@Configuration
class ConsumerConfig {

    @Bean
    CommonErrorHandler kafkaErrorHandler() {
        ExponentialBackOff backOff = new ExponentialBackOff(500, 2.0);
        backOff.setMaxInterval(10_000);
        backOff.setMaxElapsedTime(300_000);
        DefaultErrorHandler handler = new DefaultErrorHandler(backOff);
        handler.addNotRetryableExceptions(Events.MalformedEventException.class, JacksonException.class);
        return handler;
    }
}
