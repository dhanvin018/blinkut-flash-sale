package com.blinkut.notification.observability;

import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.MDC;
import org.springframework.kafka.listener.RecordInterceptor;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Consumed events: puts the event's {@code correlation_id} (and type, id) into the MDC for the
 * listener, so its logs and any events it writes carry the same id (M7). Spring Boot applies a
 * {@code RecordInterceptor} bean to the default listener container factory.
 */
@Component
public class CorrelationRecordInterceptor implements RecordInterceptor<Object, Object> {

    private final JsonMapper json;

    public CorrelationRecordInterceptor(JsonMapper json) {
        this.json = json;
    }

    @Override
    public ConsumerRecord<Object, Object> intercept(ConsumerRecord<Object, Object> record,
            Consumer<Object, Object> consumer) {
        String correlation = null;
        try {
            JsonNode event = json.readTree(String.valueOf(record.value()));
            correlation = event.path("correlation_id").asString(null);
            MDC.put("event_type", event.path("event_type").asString(""));
            MDC.put("event_id", event.path("event_id").asString(""));
        } catch (RuntimeException notJson) {
            // The listener rejects it; it still gets an id to find the log line by.
        }
        MDC.put(Correlation.MDC_KEY, Correlation.accept(correlation));
        return record;
    }

    @Override
    public void afterRecord(ConsumerRecord<Object, Object> record, Consumer<Object, Object> consumer) {
        MDC.remove(Correlation.MDC_KEY);
        MDC.remove("event_type");
        MDC.remove("event_id");
    }
}
