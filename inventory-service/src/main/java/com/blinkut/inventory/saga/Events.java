package com.blinkut.inventory.saga;

import java.util.UUID;
import tools.jackson.databind.JsonNode;

/** Strict field access for consumed events: a missing field is a malformed event, not a default. */
final class Events {

    private Events() {}

    static String text(JsonNode event, String field) {
        JsonNode v = event.get(field);
        if (v == null || !v.isString() || v.asString().isBlank()) {
            throw new MalformedEventException("missing or non-text field '" + field + "'");
        }
        return v.asString();
    }

    static UUID uuid(JsonNode event, String field) {
        try {
            return UUID.fromString(text(event, field));
        } catch (IllegalArgumentException e) {
            throw new MalformedEventException("field '" + field + "' is not a UUID");
        }
    }

    /** Retrying can't fix it: the error handler skips it at once (logged) instead of blocking the partition. */
    static final class MalformedEventException extends RuntimeException {
        MalformedEventException(String message) {
            super(message);
        }
    }
}
