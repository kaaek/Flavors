package com.flavors.service;

public interface UserSessionService {

    /**
     * Ends every login of a user at once: deletes their refresh tokens, denies the access tokens still in
     * flight, and publishes {@code UserSessionsRevoked} so the other services do the same. Call it inside the
     * transaction of the change that caused it (password reset, suspension).
     *
     * @param reason {@code PASSWORD_RESET} or {@code SUSPENDED}
     */
    void revokeAll(long userId, String reason);
}
