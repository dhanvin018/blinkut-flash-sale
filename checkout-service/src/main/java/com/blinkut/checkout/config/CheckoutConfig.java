package com.blinkut.checkout.config;

import java.time.Clock;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class CheckoutConfig {

    /** A bean so tests can pin "now" for the webhook timestamp check. */
    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }
}
