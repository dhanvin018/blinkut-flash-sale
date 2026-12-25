package com.blinkut.paymentmock.payment;

import static com.blinkut.paymentmock.payment.PaymentMockTest.await;
import static com.blinkut.paymentmock.payment.PaymentMockTest.order;
import static org.assertj.core.api.Assertions.assertThat;

import com.blinkut.paymentmock.PaymentMockApplication;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** O7: a deploy restarts the provider. It must still know its payments, and finish the ones it had started. */
class PaymentMockRestartTest {

    static final WebhookReceiver RECEIVER = PaymentMockTest.newReceiver();

    /** Owned by the test, not by Spring: Spring would stop it together with the "restarting" app. */
    static final PostgreSQLContainer DB = new PostgreSQLContainer("postgres:16-alpine");

    @BeforeAll
    static void startDatabase() {
        DB.start();
    }

    @AfterAll
    static void stop() {
        DB.stop();
        RECEIVER.close();
    }

    private static ConfigurableApplicationContext start(String delay) {
        return new SpringApplicationBuilder(PaymentMockApplication.class)
                .run("--server.port=0", "--spring.datasource.url=" + DB.getJdbcUrl(),
                        "--spring.datasource.username=" + DB.getUsername(),
                        "--spring.datasource.password=" + DB.getPassword(),
                        "--payment-mock.webhook-secret=test-only-secret",
                        "--payment-mock.webhook-url=" + RECEIVER.url(),
                        "--payment-mock.delay-min=" + delay, "--payment-mock.delay-max=" + delay,
                        "--payment-mock.failure-rate=0", "--payment-mock.duplicate-rate=0");
    }

    @Test
    @DisplayName("paid, provider restarts, then a refund → REFUNDED (it was 404 forever)")
    void refundAfterRestart() {
        String order = order();
        String paymentId;
        try (var before = start("PT0S")) {
            PaymentService payments = before.getBean(PaymentService.class);
            paymentId = payments.create(order, 49_900).payment().paymentId();
            await(() -> payments.byId(paymentId).orElseThrow().status() == PaymentStatus.SUCCEEDED);
        }
        try (var after = start("PT0S")) {
            PaymentService payments = after.getBean(PaymentService.class);
            assertThat(payments.create(order, 49_900).isNew()).as("a retried create is still no second charge").isFalse();
            assertThat(payments.refund(paymentId).orElseThrow().status()).isEqualTo(PaymentStatus.REFUNDED);
        }
    }

    @Test
    @DisplayName("restart while PENDING → the outcome still comes, with one webhook")
    void pendingPaymentSettlesAfterRestart() {
        String order = order();
        try (var before = start("PT3S")) {
            before.getBean(PaymentService.class).create(order, 100);
        }
        assertThat(RECEIVER.deliveriesFor(order)).as("nothing sent before the restart").isEmpty();
        try (var after = start("PT3S")) {
            await(() -> RECEIVER.deliveriesFor(order).size() == 1);
            assertThat(after.getBean(PaymentService.class).byOrder(order).orElseThrow().status())
                    .isEqualTo(PaymentStatus.SUCCEEDED);
        }
    }

    @Test
    @DisplayName("20 creates for one order at once → one payment, created once")
    void concurrentCreatesChargeOnce() throws Exception {
        String order = order();
        try (var app = start("PT5S"); var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            PaymentService payments = app.getBean(PaymentService.class);
            List<Callable<PaymentService.Created>> calls = new ArrayList<>();
            for (int i = 0; i < 20; i++) {
                calls.add(() -> payments.create(order, 100));
            }
            List<PaymentService.Created> results = new ArrayList<>();
            for (var f : pool.invokeAll(calls)) {
                results.add(f.get());
            }
            assertThat(results).filteredOn(PaymentService.Created::isNew).hasSize(1);
            assertThat(results).extracting(c -> c.payment().paymentId()).containsOnly(results.getFirst().payment().paymentId());
        }
    }
}
