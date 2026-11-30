package com.flavors.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.Test;

class StuckOperationAlertTest {

    private static final Instant NOW = Instant.parse("2026-11-30T12:00:00Z");

    @Test
    void retryableFailuresAreStuckFromTheTenthAttempt() {
        assertThat(StuckOperationAlert.isStuck(9, false)).isFalse();
        assertThat(StuckOperationAlert.isStuck(10, false)).isTrue();
        assertThat(raise(9, false, null)).isFalse();
        assertThat(raise(10, false, null)).isTrue();
    }

    @Test
    void aFailureThatRetryingCannotFixIsStuckAtOnce() {
        assertThat(StuckOperationAlert.isStuck(0, true)).isFalse();
        assertThat(StuckOperationAlert.isStuck(1, true)).isTrue();
        assertThat(raise(1, true, null)).isTrue();
    }

    @Test
    void theAlertRepeatsAtMostOnceADay() {
        assertThat(raise(11, false, NOW.minus(Duration.ofHours(23)))).isFalse();
        assertThat(raise(300, false, NOW.minus(Duration.ofDays(1)))).isTrue();
    }

    private static boolean raise(int attempts, boolean retryCannotHelp, Instant lastAlertedAt) {
        return StuckOperationAlert.raiseIfDue("refund", attempts, retryCannotHelp, lastAlertedAt, NOW,
                Map.of("operationId", 1L));
    }
}
