package com.blinkut.inventory.reservation;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * Turns on the scheduled sweeper. Off with {@code inventory.sweeper.enabled=false} (tests that call
 * {@link ReservationSweeper#sweepOnce()} themselves and need to count what it released).
 */
@Configuration
@EnableScheduling
@ConditionalOnProperty(name = "inventory.sweeper.enabled", havingValue = "true", matchIfMissing = true)
class SchedulingConfig {
}
