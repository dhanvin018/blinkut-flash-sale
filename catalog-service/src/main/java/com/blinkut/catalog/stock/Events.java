package com.blinkut.catalog.stock;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import tools.jackson.databind.JsonNode;

/** Strict field readers: a malformed event is skipped at once (logged), never retried forever. */
final class Events {

    private Events() {}

    static String text(JsonNode event, String field) {
        JsonNode v = event.get(field);
        if (v == null || !v.isString() || v.asString().isBlank()) {
            throw new MalformedEventException("missing or non-text field '" + field + "'");
        }
        return v.asString();
    }

    static int integer(JsonNode event, String field) {
        JsonNode v = event.get(field);
        if (v == null || !v.isIntegralNumber()) {
            throw new MalformedEventException("missing or non-integer field '" + field + "'");
        }
        return v.asInt();
    }

    static long longValue(JsonNode event, String field) {
        JsonNode v = event.get(field);
        if (v == null || !v.isIntegralNumber()) {
            throw new MalformedEventException("missing or non-integer field '" + field + "'");
        }
        return v.asLong();
    }

    static Instant instant(JsonNode event, String field) {
        try {
            return Instant.parse(text(event, field));
        } catch (DateTimeParseException e) {
            throw new MalformedEventException("field '" + field + "' is not an ISO-8601 instant");
        }
    }

    static final class MalformedEventException extends RuntimeException {
        MalformedEventException(String message) {
            super(message);
        }
    }
}
