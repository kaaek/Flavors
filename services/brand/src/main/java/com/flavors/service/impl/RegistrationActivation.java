package com.flavors.service.impl;

import com.flavors.exception.IdentityUnavailableException;
import org.springframework.jdbc.core.JdbcTemplate;
import com.flavors.service.IdentityClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The last step of a registration, after the profile rows are committed: ask identity to activate the account.
 * The call is idempotent, so a lost answer is retried once. If it still fails, the account's real state decides:
 * already active means activation did land, so the profile stays; still pending means the committed profile rows
 * are removed and then the pending account is deleted. Either way there is never an active login without a
 * profile.
 */
@Component
class RegistrationActivation {

    private final IdentityClient identity;
    // TEMPORARY CROSS-READ: app_user belongs to identity (docs/Microservices-Brand.md, cross-read 7).
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;

    RegistrationActivation(IdentityClient identity, JdbcTemplate jdbc, TransactionTemplate tx) {
        this.identity = identity;
        this.jdbc = jdbc;
        this.tx = tx;
    }

    void activate(long userId, Runnable deleteProfile) {
        try {
            identity.activate(userId);
            return;
        } catch (IdentityUnavailableException first) {
            try {
                identity.activate(userId);
                return;
            } catch (IdentityUnavailableException second) {
                if (!isActive(userId)) {
                    tx.executeWithoutResult(status -> deleteProfile.run());
                    identity.deletePending(userId);
                    throw second;
                }
                return;
            }
        }
    }

    private boolean isActive(long userId) {
        return jdbc.query("SELECT status FROM app_user WHERE id = ?", (rs, i) -> rs.getString(1), userId)
                .stream().anyMatch("ACTIVE"::equals);
    }
}
