package com.blinkut.checkout.saga;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * How a stuck saga shows up (O13, M7): the age of the oldest order in each waiting state. A healthy
 * system keeps these near the timers (PAYMENT_PENDING ≤ 2 min, PAID ≤ 1 min); a line that keeps
 * climbing means a timer or a consumer is broken. Read on each scrape (every 15 s); cheap with the
 * V4 partial index on (status, updated_at).
 */
@Component
class SagaGauges {

    SagaGauges(JdbcClient jdbc, MeterRegistry meters) {
        for (String status : List.of("PAYMENT_PENDING", "PAID", "REFUNDING")) {
            Gauge.builder("saga.oldest.age", () -> jdbc.sql("""
                            SELECT coalesce(extract(epoch FROM now() - min(updated_at)), 0) FROM orders
                             WHERE status = :s
                            """).param("s", status).query(Double.class).single())
                    .tag("status", status)
                    .baseUnit("seconds")
                    .description("Age of the oldest order waiting in this saga state")
                    .register(meters);
            Gauge.builder("saga.orders.waiting", () -> jdbc.sql(
                            "SELECT count(*) FROM orders WHERE status = :s").param("s", status).query(Long.class).single())
                    .tag("status", status)
                    .register(meters);
        }
    }
}
