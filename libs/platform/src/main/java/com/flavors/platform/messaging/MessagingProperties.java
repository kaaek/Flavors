package com.flavors.platform.messaging;

import java.time.Duration;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * {@code flavors.platform.messaging.*}
 *
 * @param retryDelays     the wait before attempt 2, 3, ... of a failed message; the last one repeats. Each delay is one TTL
 *                        queue per consumer queue, named after it ({@code <queue>.retry.30s}), so changing the list never
 *                        clashes with a queue the broker already holds.
 * @param maxAttempts     deliveries (the first one included) before a message goes to the dead-letter queue
 * @param deliveryLimit   the broker-side safety net of a quorum queue (redeliveries after a crash or a nack)
 * @param consumersEnabled turn the domain event consumers off (tests that have no broker)
 */
@ConfigurationProperties("flavors.platform.messaging")
public record MessagingProperties(
        List<Duration> retryDelays,
        Integer maxAttempts,
        Integer deliveryLimit,
        Boolean consumersEnabled) {

    public MessagingProperties {
        if (retryDelays == null || retryDelays.isEmpty()) {
            retryDelays = List.of(Duration.ofSeconds(5), Duration.ofSeconds(30), Duration.ofMinutes(2));
        }
        if (maxAttempts == null) {
            maxAttempts = 10;
        }
        if (deliveryLimit == null) {
            deliveryLimit = 20;
        }
        if (consumersEnabled == null) {
            consumersEnabled = true;
        }
    }
}
