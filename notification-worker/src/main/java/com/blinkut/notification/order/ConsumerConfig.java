package com.blinkut.notification.order;

import io.micrometer.core.instrument.MeterRegistry;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.config.TopicConfig;
import org.apache.kafka.common.header.internals.RecordHeaders;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.CommonErrorHandler;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.listener.ListenerExecutionFailedException;
import org.springframework.util.backoff.ExponentialBackOff;
import tools.jackson.core.JacksonException;

/**
 * What a failing listener does (Spring Boot wires this bean into every listener container).
 *
 * <p>Retry with backoff (0.5 s doubling to 10 s, for up to 5 minutes) while the partition waits, which
 * keeps per-key order through a database blip. Still failing, or malformed (can never succeed): park it in
 * this consumer's dead-letter topic and move on (ADR 0007). The offset advances only once the broker has the
 * dead letter; if that send fails, the event is retried, not lost. Inspect and replay: deploy/dlq.sh.
 * Each service has its own copy (DECISIONS #62, #70).
 */
@Configuration
class ConsumerConfig {

    private static final Logger log = LoggerFactory.getLogger(ConsumerConfig.class);
    static final String CONSUMER = "notification-worker";
    static final String DEAD_LETTERS = CONSUMER + ".dlq";

    /** One partition: volume is tiny and the tool lists it in order. Kept longer than the source topics. */
    @Bean
    NewTopic deadLetters() {
        return TopicBuilder.name(DEAD_LETTERS).partitions(1).replicas(1)
                .config(TopicConfig.RETENTION_MS_CONFIG, String.valueOf(Duration.ofDays(30).toMillis()))
                .build();
    }

    @Bean
    CommonErrorHandler kafkaErrorHandler(KafkaTemplate<String, String> kafka, MeterRegistry meters,
            @Value("${consumer.retry.max-elapsed:PT5M}") Duration maxElapsed) {
        ExponentialBackOff backOff = new ExponentialBackOff(500, 2.0);
        backOff.setMaxInterval(10_000);
        backOff.setMaxElapsedTime(maxElapsed.toMillis());

        DeadLetterPublishingRecoverer park = new DeadLetterPublishingRecoverer(kafka,
                (record, e) -> new TopicPartition(DEAD_LETTERS, 0));
        // Two short readable headers instead of Spring's set: those are partly binary, and the stack trace
        // (already in our logs) could push the record over the broker's size limit.
        park.excludeHeader(DeadLetterPublishingRecoverer.HeaderNames.HeadersToAdd.values());
        park.setHeadersFunction((record, e) -> new RecordHeaders()
                .add("dlq-error", describe(e).getBytes(StandardCharsets.UTF_8))
                .add("dlq-origin", (record.topic() + "/" + record.partition() + "@" + record.offset())
                        .getBytes(StandardCharsets.UTF_8)));

        DefaultErrorHandler handler = new DefaultErrorHandler((record, e) -> {
            park.accept(record, e); // throws if the broker refuses it → the event is retried
            meters.counter("consumer.dead_lettered", "consumer", CONSUMER,
                    "error", cause(e).getClass().getSimpleName()).increment();
            log.error("event parked in {} from {}/{}@{} key={}: {}", DEAD_LETTERS, record.topic(),
                    record.partition(), record.offset(), record.key(), describe(e));
        }, backOff);
        handler.addNotRetryableExceptions(JacksonException.class, IllegalArgumentException.class);
        return handler;
    }

    /** The listener's own exception, without Spring's wrapper. */
    private static Throwable cause(Exception e) {
        return e instanceof ListenerExecutionFailedException && e.getCause() != null ? e.getCause() : e;
    }

    private static String describe(Exception e) {
        Throwable c = cause(e);
        String text = (c.getClass().getSimpleName() + ": " + c.getMessage()).replaceAll("\\s+", " ");
        return text.length() <= 300 ? text : text.substring(0, 300);
    }
}
