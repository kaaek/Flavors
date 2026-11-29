package com.flavors.platform.messaging;

/**
 * A handler throws this when the message is fine but cannot be applied yet, for example a release command that arrives
 * while the escrow is still PENDING because its hold is lagging (design R9). The consumer parks it in a retry queue and
 * the next delivery tries again later; it is never rejected or lost. After the attempts run out it lands in the
 * dead-letter queue, where operations see it.
 */
public class RetryLaterException extends RuntimeException {

    public RetryLaterException(String message) {
        super(message);
    }
}
