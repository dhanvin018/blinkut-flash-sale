package com.blinkut.checkout.order;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/**
 * Writes events to the outbox table in the caller's transaction (ADR 0004): the event exists if and
 * only if the business change committed (no dual write). {@link com.blinkut.checkout.outbox.OutboxRelay} publishes them.
 */
@Component
public class Outbox {

    public static final String ORDER_EVENTS = "order.events";

    private final JdbcClient jdbc;
    private final JsonMapper json;

    public Outbox(JdbcClient jdbc, JsonMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    /**
     * @param fields event-specific fields; the envelope (event_id, event_type, event_version,
     *     occurred_at, aggregate_id) is added here (ADR 0004 D5)
     */
    public UUID append(String topic, String key, String eventType, Map<String, Object> fields) {
        UUID eventId = UUID.randomUUID();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("event_id", eventId);
        payload.put("event_type", eventType);
        payload.put("event_version", 1);
        payload.put("occurred_at", Instant.now().toString());
        payload.put("aggregate_id", key);
        String correlation = com.blinkut.checkout.observability.Correlation.current();
        if (correlation != null) {
            payload.put("correlation_id", correlation); // M7: the cause of this event, for log search
        }
        payload.putAll(fields);
        jdbc.sql("""
                INSERT INTO outbox (event_id, topic, msg_key, event_type, payload)
                VALUES (:id, :topic, :key, :type, CAST(:payload AS jsonb))
                """)
                .param("id", eventId)
                .param("topic", topic)
                .param("key", key)
                .param("type", eventType)
                .param("payload", json.writeValueAsString(payload))
                .update();
        return eventId;
    }
}
