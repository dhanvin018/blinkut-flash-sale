package com.blinkut.checkout.outbox;

import static org.awaitility.Awaitility.await;

import com.blinkut.checkout.TestcontainersConfiguration;
import com.blinkut.checkout.order.Outbox;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** The scheduled runner is on by default: an appended event gets published with nobody calling the relay. */
@SpringBootTest(properties = "checkout.webhook.secret=test-only-secret")
@Import(TestcontainersConfiguration.class)
class OutboxRelayRunnerTest {

    @Autowired Outbox outbox;
    @Autowired JdbcClient jdbc;
    @Autowired PlatformTransactionManager txManager;

    @Test
    @DisplayName("the runner publishes a committed event within seconds on its own")
    void runnerPublishes() {
        UUID id = new TransactionTemplate(txManager).execute(s ->
                outbox.append(Outbox.ORDER_EVENTS, UUID.randomUUID().toString(), "OrderCreated", Map.of()));

        await().atMost(Duration.ofSeconds(10)).until(() -> jdbc.sql(
                "SELECT published_at IS NOT NULL FROM outbox WHERE event_id = :id")
                .param("id", id).query(Boolean.class).single());
    }
}
