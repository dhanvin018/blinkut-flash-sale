package com.blinkut.inventory.contract;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.networknt.schema.JsonSchema;
import com.networknt.schema.JsonSchemaFactory;
import com.networknt.schema.SpecVersion;
import com.networknt.schema.ValidationMessage;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Checks a real event payload against its published schema in {@code docs/events/} (M1, O11). The
 * producer's tests and the consumer's tests both use the same files, so renaming a field breaks a
 * build instead of production. Copied per service on purpose (DECISIONS #62: no shared library).
 */
public final class EventContract {

    private static final Path DIR = Path.of("..", "docs", "events");
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final JsonSchemaFactory FACTORY = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012);
    private static final Map<String, JsonSchema> SCHEMAS = new ConcurrentHashMap<>();

    private EventContract() {}

    /** @return the problems; empty when the payload matches the schema of its own event_type */
    public static Set<ValidationMessage> problems(String payloadJson) {
        try {
            JsonNode payload = JSON.readTree(payloadJson);
            String type = payload.path("event_type").asText();
            JsonSchema schema = SCHEMAS.computeIfAbsent(type, t -> {
                Path file = DIR.resolve(t + ".schema.json");
                if (!Files.exists(file)) {
                    throw new AssertionError("no schema for event type '" + t + "' in " + DIR.toAbsolutePath()
                            + ": every event must be documented (M1)");
                }
                try {
                    return FACTORY.getSchema(Files.readString(file));
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
            return schema.validate(payload, executionContext -> executionContext.getExecutionConfig()
                    .setFormatAssertionsEnabled(true));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
