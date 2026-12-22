package com.blinkut.checkout.client;

/** A dependency is down or answered 5xx: transient, so the caller may retry (checkout answers 503). */
public class UpstreamUnavailableException extends RuntimeException {
    public UpstreamUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
