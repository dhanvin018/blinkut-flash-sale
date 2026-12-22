package com.blinkut.checkout.idempotency;

import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * {@code Idempotency-Key} handling for POST /api/checkout (ADR 0003 step 1), the same contract as
 * Stripe's: the first request with a key owns it; a retry gets the stored response byte for byte;
 * the same key with a different request is a client bug (422); a retry while the first is still
 * running gets 409.
 *
 * <p>The claim is one autocommitted INSERT ... ON CONFLICT, so a second request with the key sees it at
 * once. IN_PROGRESS is a <b>lease</b>: a request that crashed mid-way leaves its key IN_PROGRESS, and
 * after {@code lease} another request may take it over instead of getting 409 forever.
 */
@Component
public class IdempotencyStore {

    /** Outcome of {@link #begin}. */
    public sealed interface Begin {
        /** This request owns the key: do the work, then {@link #complete} or {@link #abandon}. */
        record Owned() implements Begin {}

        /** Already done: send exactly this. */
        record Replay(int status, String body) implements Begin {}

        /** The first request with this key is still running. */
        record InProgress() implements Begin {}

        /** The key was used for a different request. */
        record Mismatch() implements Begin {}
    }

    private final JdbcClient jdbc;
    private final Duration lease;

    public IdempotencyStore(JdbcClient jdbc, @Value("${checkout.idempotency.lease:PT30S}") Duration lease) {
        this.jdbc = jdbc;
        this.lease = lease;
    }

    public Begin begin(String userId, String key, String requestHash) {
        int claimed = jdbc.sql("""
                INSERT INTO idempotency_keys (user_id, idem_key, request_hash, state)
                VALUES (:user, :key, :hash, 'IN_PROGRESS')
                ON CONFLICT (user_id, idem_key) DO NOTHING
                """)
                .param("user", userId).param("key", key).param("hash", requestHash)
                .update();
        if (claimed == 1) {
            return new Begin.Owned();
        }
        record Row(String hash, String state, Integer status, String body) {}
        Row row = jdbc.sql("""
                SELECT request_hash, state, response_status, response_body
                  FROM idempotency_keys WHERE user_id = :user AND idem_key = :key
                """)
                .param("user", userId).param("key", key)
                .query((rs, n) -> new Row(rs.getString(1), rs.getString(2), (Integer) rs.getObject(3), rs.getString(4)))
                .optional()
                // Abandoned between our INSERT and this SELECT: rare; the client simply retries.
                .orElse(new Row(requestHash, "IN_PROGRESS", null, null));
        if (!row.hash().equals(requestHash)) {
            return new Begin.Mismatch();
        }
        if ("COMPLETED".equals(row.state())) {
            return new Begin.Replay(row.status(), row.body());
        }
        // Take over an expired lease (guarded: of two takers, one wins).
        int takenOver = jdbc.sql("""
                UPDATE idempotency_keys SET updated_at = now()
                 WHERE user_id = :user AND idem_key = :key AND state = 'IN_PROGRESS'
                   AND updated_at < now() - make_interval(secs => :lease)
                """)
                .param("user", userId).param("key", key).param("lease", lease.toMillis() / 1000.0)
                .update();
        return takenOver == 1 ? new Begin.Owned() : new Begin.InProgress();
    }

    /**
     * Stores the final response. Call it inside the transaction that made the change, so "order
     * created" and "key completed" commit together or not at all.
     */
    public void complete(String userId, String key, int status, String body) {
        int updated = jdbc.sql("""
                UPDATE idempotency_keys
                   SET state = 'COMPLETED', response_status = :status, response_body = :body, updated_at = now()
                 WHERE user_id = :user AND idem_key = :key AND state = 'IN_PROGRESS'
                """)
                .param("status", status).param("body", body).param("user", userId).param("key", key)
                .update();
        if (updated != 1) {
            // Our lease expired and another request took the key: roll back rather than answer twice.
            throw new IllegalStateException("idempotency key " + key + " no longer owned by this request");
        }
    }

    /** Gives the key back after a transient failure (e.g. inventory down), so a retry can do the work. */
    public void abandon(String userId, String key) {
        jdbc.sql("DELETE FROM idempotency_keys WHERE user_id = :user AND idem_key = :key AND state = 'IN_PROGRESS'")
                .param("user", userId).param("key", key).update();
    }
}
