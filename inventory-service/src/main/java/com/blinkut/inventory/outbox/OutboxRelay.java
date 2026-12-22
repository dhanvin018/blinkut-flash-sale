package com.blinkut.inventory.outbox;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Publishes outbox rows to the broker (ADR 0004 D6). The same class lives in checkout-service
 * (copied, not shared: DECISIONS #61); change both together. Rows are written by business transactions
 * ({@code Outbox.append}); this class is the only reader.
 *
 * <p><b>One batch = one transaction:</b> take the relay lock, read up to N unpublished rows in id
 * order, send them all, wait for every broker ack, mark them published, commit. A failed or timed-out
 * send throws, the transaction rolls back, and the same rows are sent again on the next run:
 * <b>at-least-once</b>. Consumers dedupe on {@code event_id}.
 *
 * <p><b>Why a lock, and why not SKIP LOCKED:</b> two relays taking different batches would publish a
 * key's events in parallel, so a consumer could see OrderPaid before OrderCreated. The advisory lock
 * makes exactly one relay active (the others return 0), so publish order = id order. It is
 * transaction-scoped: it is released by COMMIT/ROLLBACK, including when the JVM dies (the connection
 * drops), so a crashed relay never blocks the next one.
 *
 * <p><b>Why id order is a safe per-key order:</b> a business transaction inserts its outbox row after
 * it has locked the aggregate row (order, reservation), and holds that lock until commit. The next
 * change to the same aggregate waits for the lock, so its outbox id is larger and it commits later.
 * Ids of <i>different</i> keys can commit out of order (id 11 visible before id 10); that is harmless
 * because the relay selects {@code published_at IS NULL}, not "ids above a high-water mark", so id 10
 * is picked up on the next run.
 *
 * <p>Holding a transaction across the broker call is acceptable here: it holds no lock the request
 * path needs (no FOR UPDATE on outbox rows, only the advisory lock and, at the end, row locks on rows
 * no one else updates), and the send is bounded by {@code outbox.relay.send-timeout}.
 */
@Component
public class OutboxRelay {

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final KafkaTemplate<String, String> kafka;
    private final String lockName;
    private final int batchSize;
    private final Duration sendTimeout;
    private final Counter published;

    public OutboxRelay(JdbcClient jdbc, PlatformTransactionManager txManager,
            KafkaTemplate<String, String> kafka, MeterRegistry meters,
            @Value("${spring.application.name}") String app,
            @Value("${outbox.relay.batch-size:100}") int batchSize,
            @Value("${outbox.relay.send-timeout:PT15S}") Duration sendTimeout) {
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(txManager);
        this.kafka = kafka;
        // Advisory locks are per database. Inventory has its own instance, but checkout's copy shares
        // pg-main with catalog and notification, so both copies name the lock after the service.
        this.lockName = "outbox-relay:" + app;
        this.batchSize = batchSize;
        this.sendTimeout = sendTimeout;
        this.published = Counter.builder("outbox.published").description("outbox rows published")
                .register(meters);
        // "How far behind is the relay?" at 3 am: age of the oldest unpublished row (0 when caught up).
        Gauge.builder("outbox.oldest.unpublished.age", this, OutboxRelay::oldestUnpublishedSeconds)
                .baseUnit("seconds").register(meters);
    }

    /**
     * Publishes until the backlog is empty or another relay holds the lock.
     *
     * @return rows published by this call
     * @throws OutboxPublishException if a send failed; nothing from that batch is marked published
     */
    public int publishPending() {
        int total = 0;
        while (true) {
            Integer sent = tx.execute(status -> publishBatch());
            int n = sent == null ? 0 : sent;
            total += n;
            if (n < batchSize) {
                return total;
            }
        }
    }

    private int publishBatch() {
        Boolean leader = jdbc.sql("SELECT pg_try_advisory_xact_lock(hashtext(:name))")
                .param("name", lockName)
                .query(Boolean.class)
                .single();
        if (!Boolean.TRUE.equals(leader)) {
            return 0; // another instance is publishing; it will drain the backlog
        }

        List<Row> rows = jdbc.sql("""
                SELECT id, event_id, topic, msg_key, event_type, CAST(payload AS text) AS payload
                  FROM outbox
                 WHERE published_at IS NULL
                 ORDER BY id
                 LIMIT :limit
                """)
                .param("limit", batchSize)
                .query((rs, n) -> new Row(rs.getLong("id"), rs.getObject("event_id", UUID.class),
                        rs.getString("topic"), rs.getString("msg_key"), rs.getString("event_type"),
                        rs.getString("payload")))
                .list();
        if (rows.isEmpty()) {
            return 0;
        }

        // Send all, then wait for all: one round of acks per batch instead of one per row. The idempotent
        // producer keeps the order of sends to one partition even with several requests in flight.
        List<CompletableFuture<SendResult<String, String>>> acks = new ArrayList<>(rows.size());
        for (Row row : rows) {
            ProducerRecord<String, String> record =
                    new ProducerRecord<>(row.topic(), row.key(), row.payload());
            record.headers()
                    .add("event_id", row.eventId().toString().getBytes(StandardCharsets.UTF_8))
                    .add("event_type", row.eventType().getBytes(StandardCharsets.UTF_8));
            acks.add(kafka.send(record));
        }
        try {
            CompletableFuture.allOf(acks.toArray(CompletableFuture[]::new))
                    .get(sendTimeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new OutboxPublishException("interrupted while waiting for broker acks", e);
        } catch (ExecutionException | TimeoutException e) {
            // Some rows of this batch may have reached the broker; they are sent again (duplicates are
            // the consumers' problem by design, ADR 0004 D6).
            throw new OutboxPublishException("broker did not ack outbox batch starting at id "
                    + rows.getFirst().id(), e);
        }

        jdbc.sql("UPDATE outbox SET published_at = now() WHERE id IN (:ids)")
                .param("ids", rows.stream().map(Row::id).toList())
                .update();
        published.increment(rows.size());
        return rows.size();
    }

    private double oldestUnpublishedSeconds() {
        Double age = jdbc.sql("""
                SELECT EXTRACT(EPOCH FROM now() - min(created_at)) FROM outbox WHERE published_at IS NULL
                """)
                .query(Double.class)
                .optional()
                .orElse(null);
        return age == null ? 0 : age;
    }

    private record Row(long id, UUID eventId, String topic, String key, String eventType,
            String payload) {}

    /** A batch could not be published; it was rolled back and will be retried. */
    public static class OutboxPublishException extends RuntimeException {
        OutboxPublishException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
