package com.blinkut.checkout.saga;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * Turns on {@link SagaJobs#tick()}. Off with {@code checkout.saga.jobs.enabled=false}: tests that call
 * the jobs themselves and must not race a scheduled run.
 */
@Configuration
@EnableScheduling
@ConditionalOnProperty(name = "checkout.saga.jobs.enabled", havingValue = "true", matchIfMissing = true)
class SagaSchedulingConfig {
}
