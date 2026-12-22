package com.blinkut.checkout.webhook;

import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Verifies {@code X-Signature: t=<unix seconds>,v1=<hex HMAC-SHA256(secret, "<t>.<raw body>")>}
 * (brief; DECISIONS #46). Three rules, each stopping one attack:
 * <ol>
 *   <li><b>HMAC over the raw bytes</b>: only a holder of the secret can sign, and any change to the
 *       body breaks it. Never verify re-serialised JSON: whitespace or field order would differ.</li>
 *   <li><b>{@code t} within ±tolerance of now</b>: a captured webhook can't be replayed later, because
 *       {@code t} is inside the signed bytes and can't be refreshed without the secret.</li>
 *   <li><b>Constant-time compare</b> ({@link MessageDigest#isEqual}): a normal equals returns at the
 *       first wrong byte, and the timing tells an attacker how much of a guess was right.</li>
 * </ol>
 * Several {@code v1} values are allowed (providers send two while rotating secrets): any match passes.
 */
@Component
public class SignatureVerifier {

    private final SecretKeySpec key;
    private final Duration tolerance;
    private final Clock clock;

    public SignatureVerifier(@Value("${checkout.webhook.secret}") String secret,
            @Value("${checkout.webhook.tolerance:PT5M}") Duration tolerance, Clock clock) {
        if (secret == null || secret.isBlank()) {
            throw new IllegalStateException("checkout.webhook.secret (PAYMENT_WEBHOOK_SECRET) must be set");
        }
        this.key = new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256");
        this.tolerance = tolerance;
        this.clock = clock;
    }

    public boolean verify(String header, byte[] rawBody) {
        if (header == null || header.length() > 1024) {
            return false;
        }
        Long t = null;
        List<String> signatures = new ArrayList<>();
        for (String part : header.split(",")) {
            int eq = part.indexOf('=');
            if (eq < 0) {
                continue;
            }
            String name = part.substring(0, eq).trim();
            String value = part.substring(eq + 1).trim();
            if (name.equals("t")) {
                try {
                    t = Long.parseLong(value);
                } catch (NumberFormatException e) {
                    return false;
                }
            } else if (name.equals("v1")) {
                signatures.add(value.toLowerCase(Locale.ROOT));
            }
        }
        if (t == null || signatures.isEmpty()) {
            return false;
        }
        long age = Math.abs(clock.instant().getEpochSecond() - t);
        if (age > tolerance.toSeconds()) {
            return false;
        }
        byte[] expected = hexHmac(t, rawBody).getBytes(StandardCharsets.US_ASCII);
        boolean match = false;
        for (String s : signatures) {
            // No early exit: every candidate is compared, in constant time.
            match |= MessageDigest.isEqual(expected, s.getBytes(StandardCharsets.US_ASCII));
        }
        return match;
    }

    String hexHmac(long t, byte[] body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(key);
            mac.update((t + ".").getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(mac.doFinal(body));
        } catch (NoSuchAlgorithmException | InvalidKeyException e) {
            throw new IllegalStateException(e);
        }
    }
}
