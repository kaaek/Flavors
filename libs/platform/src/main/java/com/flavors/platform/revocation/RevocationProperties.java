package com.flavors.platform.revocation;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * {@code flavors.platform.revocation.*}
 *
 * @param enabled   consume identity's revocation events (needs RabbitMQ). Off, the deny-list still exists
 *                  (identity feeds its own directly) but other services only learn about a revoked login
 *                  when its access token expires
 * @param retention how long an entry is kept; must be longer than the access-token lifetime (5 minutes)
 */
@ConfigurationProperties("flavors.platform.revocation")
public record RevocationProperties(Boolean enabled, Duration retention) {

    public RevocationProperties {
        if (enabled == null) {
            enabled = true;
        }
        if (retention == null) {
            retention = Duration.ofMinutes(10);
        }
    }
}
