package com.blinkut.paymentmock;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

@Import(TestcontainersConfiguration.class)
@SpringBootTest(properties = "payment-mock.webhook-secret=test-only-secret")
class PaymentMockApplicationTests {

	@Test
	void contextLoads() {
	}

}
