package com.blinkut.checkout;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

@Import(TestcontainersConfiguration.class)
@SpringBootTest(properties = "checkout.webhook.secret=test-only-secret")
class CheckoutServiceApplicationTests {

	@Test
	void contextLoads() {
	}

}
