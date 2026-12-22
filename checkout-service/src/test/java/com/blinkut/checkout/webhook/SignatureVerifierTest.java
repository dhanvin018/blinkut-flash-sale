package com.blinkut.checkout.webhook;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;

class SignatureVerifierTest {

    static final byte[] BODY = "{\"eventId\":\"evt_1\"}".getBytes(StandardCharsets.UTF_8);
    /** Computed outside Java: python hmac.new(b"test-only-secret", b"1700000000." + BODY, sha256). */
    static final String KNOWN = "0ddab19386a0fb59af1f162d466dd7159be34528f98db1153e2e1dd48ed89d1b";

    private final SignatureVerifier at1700000000 = verifierAt(1_700_000_000L);

    @Test
    void acceptsTheKnownAnswer() {
        assertThat(at1700000000.verify("t=1700000000,v1=" + KNOWN, BODY)).isTrue();
        assertThat(at1700000000.verify(" t=1700000000 , v1=" + KNOWN.toUpperCase(), BODY)).as("spaces, hex case").isTrue();
    }

    @Test
    void rejectsATamperedBodyOrWrongSecret() {
        byte[] tampered = "{\"eventId\":\"evt_2\"}".getBytes(StandardCharsets.UTF_8);
        assertThat(at1700000000.verify("t=1700000000,v1=" + KNOWN, tampered)).isFalse();
        SignatureVerifier other = new SignatureVerifier("another-secret", Duration.ofMinutes(5), fixed(1_700_000_000L));
        assertThat(other.verify("t=1700000000,v1=" + KNOWN, BODY)).isFalse();
    }

    @Test
    void rejectsAReplayedTimestampOutsideTheWindow() {
        // The same, correctly signed request, presented 400 s later: the HMAC is valid, t is too old.
        assertThat(verifierAt(1_700_000_400L).verify("t=1700000000,v1=" + KNOWN, BODY)).isFalse();
        assertThat(verifierAt(1_700_000_299L).verify("t=1700000000,v1=" + KNOWN, BODY)).as("inside 5 min").isTrue();
        assertThat(verifierAt(1_699_999_600L).verify("t=1700000000,v1=" + KNOWN, BODY)).as("future t too").isFalse();
    }

    @Test
    void acceptsAnyOfSeveralV1Values() {
        assertThat(at1700000000.verify("t=1700000000,v1=" + "0".repeat(64) + ",v1=" + KNOWN, BODY)).isTrue();
    }

    @Test
    void rejectsMalformedHeaders() {
        for (String h : new String[] {null, "", "v1=" + KNOWN, "t=1700000000", "t=abc,v1=" + KNOWN,
                "t=1700000000,v1=", "garbage", "t=1700000000;v1=" + KNOWN}) {
            assertThat(at1700000000.verify(h, BODY)).as("header %s", h).isFalse();
        }
    }

    private static SignatureVerifier verifierAt(long epochSecond) {
        return new SignatureVerifier("test-only-secret", Duration.ofMinutes(5), fixed(epochSecond));
    }

    private static Clock fixed(long epochSecond) {
        return Clock.fixed(Instant.ofEpochSecond(epochSecond), ZoneOffset.UTC);
    }
}
