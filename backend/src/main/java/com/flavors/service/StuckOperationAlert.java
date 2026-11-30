package com.flavors.service;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The one "stuck operation" rule for money operations that a job keeps retrying (EEC-108 decision, reused by EEC-110). An
 * operation needs a person after {@value #ATTEMPT_THRESHOLD} failed attempts, or at its first failure when retrying cannot
 * help (the provider cannot do it at all). The alert is one ERROR log line, repeated at most once a day; the caller keeps
 * retrying after it and shows the operation in the admin payment-monitoring view.
 */
public final class StuckOperationAlert {

    public static final int ATTEMPT_THRESHOLD = 10;
    public static final Duration REPEAT_AFTER = Duration.ofDays(1);

    private static final Logger LOGGER = LoggerFactory.getLogger(StuckOperationAlert.class);

    private StuckOperationAlert() {
    }

    public static boolean isStuck(int attempts, boolean retryCannotHelp) {
        return attempts >= ATTEMPT_THRESHOLD || (retryCannotHelp && attempts > 0);
    }

    /**
     * Logs the alert when the operation is stuck and was not alerted on in the last day.
     *
     * @return true when it logged; the caller records {@code now} as the operation's last alert
     */
    public static boolean raiseIfDue(String operation, int attempts, boolean retryCannotHelp, Instant lastAlertedAt,
                                     Instant now, Map<String, ?> details) {
        Objects.requireNonNull(now, "now");
        if (!isStuck(attempts, retryCannotHelp)
                || (lastAlertedAt != null && now.isBefore(lastAlertedAt.plus(REPEAT_AFTER)))) {
            return false;
        }
        LOGGER.error("ALERT: stuck {} after {} failed attempts: {}", operation, attempts, details);
        return true;
    }
}
