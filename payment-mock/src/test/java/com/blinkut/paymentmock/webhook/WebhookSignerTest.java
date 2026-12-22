package com.blinkut.paymentmock.webhook;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class WebhookSignerTest {

    /** Known answer computed outside Java: python hmac.new(b"test-only-secret", b"1700000000." + body, sha256). */
    @Test
    void matchesAnIndependentlyComputedHmac() {
        byte[] body = "{\"eventId\":\"evt_1\"}".getBytes(StandardCharsets.UTF_8);
        assertThat(new WebhookSigner("test-only-secret").header(1_700_000_000L, body))
                .isEqualTo("t=1700000000,v1=0ddab19386a0fb59af1f162d466dd7159be34528f98db1153e2e1dd48ed89d1b");
    }

    @Test
    void timestampIsPartOfTheSignedBytes() {
        WebhookSigner s = new WebhookSigner("test-only-secret");
        byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
        assertThat(s.hexHmac(1L, body)).isNotEqualTo(s.hexHmac(2L, body));
    }

    @Test
    void refusesABlankSecret() {
        assertThatThrownBy(() -> new WebhookSigner(" ")).isInstanceOf(IllegalArgumentException.class);
    }
}
