package com.blinkut.paymentmock.config;

import java.time.Clock;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
@EnableConfigurationProperties(PaymentMockProperties.class)
public class PaymentMockConfig {

    /** A bean so tests can pin "now" (the webhook timestamp {@code t}). */
    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }
}
