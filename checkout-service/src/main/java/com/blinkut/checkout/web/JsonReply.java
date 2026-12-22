package com.blinkut.checkout.web;

import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

/**
 * A response as stored for idempotent replay: status + the exact JSON text. Replaying the stored text
 * (not re-rendering an object) is what makes a retry's answer byte-for-byte the same.
 */
public record JsonReply(int status, String body) {

    public ResponseEntity<String> toResponse() {
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON).body(body);
    }
}
