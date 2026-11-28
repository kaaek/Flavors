package com.flavors.contracts.events.v1;

import java.time.Instant;

/**
 * Published by identity when every login of one user must stop working at once: after a password reset or
 * a suspension. Identity has already deleted the user's refresh tokens; this event also kills the access
 * tokens that are still valid (they live up to 5 minutes). Every service keeps a short deny-list keyed by
 * user id and token issue time: a token issued at or before {@code revokedBefore} is refused.
 *
 * @param userId       whose sessions are revoked
 * @param revokedBefore tokens issued at or before this instant are no longer accepted
 * @param reason       {@code PASSWORD_RESET} or {@code SUSPENDED} (for logs; consumers must not depend on it)
 */
public record UserSessionsRevokedV1(long userId, Instant revokedBefore, String reason) {

    public static final String TYPE = "identity.user-sessions-revoked";
    public static final int VERSION = 1;
}
