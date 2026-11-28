package com.flavors.platform.revocation;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jwt.Jwt;

/**
 * A short deny-list of revoked logins, keyed by user id and token issue time (plan section 1.3,
 * "Sessions"). Access tokens are valid for 5 minutes, so without it a suspended user, or the thief of a
 * reset password, would keep working for up to 5 minutes after identity revoked the refresh tokens. With
 * it, a token whose {@code iat} is at or before the revocation instant is refused immediately.
 *
 * <p>Entries are forgotten after {@code retention} (longer than the access-token lifetime, after which a
 * revoked token has expired anyway). It lives in memory and is fed by {@code identity.user-sessions-revoked}
 * and {@code identity.user-status-changed} events; a replica that restarts loses it, which is covered by
 * the refresh tokens already being gone. {@code iat} has one-second resolution, so a login in the very
 * same second as a revocation is refused too; that user simply logs in again.
 */
public class RevocationDenyList {

    private final ConcurrentMap<Long, Instant> revokedBefore = new ConcurrentHashMap<>();
    private final Duration retention;
    private final Clock clock;

    public RevocationDenyList(Duration retention, Clock clock) {
        this.retention = retention;
        this.clock = clock;
    }

    /** Refuses every token of {@code userId} issued at or before {@code before}. Keeps the later instant. */
    public void revokeSessions(long userId, Instant before) {
        revokedBefore.merge(userId, before, (a, b) -> a.isAfter(b) ? a : b);
        purge();
    }

    public boolean isRevoked(long userId, Instant issuedAt) {
        Instant before = revokedBefore.get(userId);
        return before != null && (issuedAt == null || !issuedAt.isAfter(before));
    }

    /** For the JWT decoder: fails validation for a revoked token. */
    public OAuth2TokenValidatorResult validate(Jwt jwt) {
        long userId;
        try {
            userId = Long.parseLong(jwt.getSubject());
        } catch (RuntimeException e) {
            return OAuth2TokenValidatorResult.success(); // not our token shape; another validator rejects it
        }
        if (isRevoked(userId, jwt.getIssuedAt())) {
            return OAuth2TokenValidatorResult.failure(new OAuth2Error("invalid_token",
                    "This login was revoked", null));
        }
        return OAuth2TokenValidatorResult.success();
    }

    int size() {
        return revokedBefore.size();
    }

    private void purge() {
        Instant cutoff = clock.instant().minus(retention);
        revokedBefore.values().removeIf(before -> before.isBefore(cutoff));
    }
}
