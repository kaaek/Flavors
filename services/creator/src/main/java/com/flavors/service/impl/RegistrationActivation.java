package com.flavors.service.impl;

import com.flavors.exception.IdentityUnavailableException;
import com.flavors.repository.IdentityRegistrationReadRepository;
import com.flavors.service.IdentityClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The last step of a registration, after the profile rows are committed: ask identity to activate the account.
 * Retry once after a failure. If both calls fail, keep the profile when identity is already active.
 * Otherwise follow the monolith and brand compensation sequence. See the creator service README
 * for the limits of the status check and best-effort cleanup.
 */
@Component
class RegistrationActivation {

    private final IdentityClient identity;
    private final IdentityRegistrationReadRepository users;
    private final TransactionTemplate tx;

    RegistrationActivation(IdentityClient identity, IdentityRegistrationReadRepository users, TransactionTemplate tx) {
        this.identity = identity;
        this.users = users;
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
                if (users.statusOf(userId).filter("ACTIVE"::equals).isPresent()) {
                    return;
                }
                tx.executeWithoutResult(status -> deleteProfile.run());
                identity.deletePending(userId);
                throw second;
            }
        }
    }
}
