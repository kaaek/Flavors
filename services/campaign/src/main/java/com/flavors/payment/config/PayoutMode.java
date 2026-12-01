package com.flavors.payment.config;

import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;

/** The configured payout capability exposed in campaign's payment read model. */
public enum PayoutMode {
    DISABLED, SIMULATED;

    public static PayoutMode configured(Environment environment) {
        String mode = environment.getProperty("flavors.payout.mode", "disabled");
        if ("disabled".equals(mode)) {
            return DISABLED;
        }
        if (!"simulated".equals(mode)) {
            throw new IllegalStateException("No verified real payout adapter is available.");
        }
        if (environment.acceptsProfiles(Profiles.of("prod", "production"))) {
            throw new IllegalStateException("Simulated payouts are forbidden in production.");
        }
        if (!environment.acceptsProfiles(Profiles.of("dev", "test", "staging"))) {
            throw new IllegalStateException("Simulated payouts require dev, test, or staging.");
        }
        return SIMULATED;
    }
}
