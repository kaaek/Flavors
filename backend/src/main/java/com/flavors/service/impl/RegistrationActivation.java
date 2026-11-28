package com.flavors.service.impl;

import com.flavors.enums.UserStatus;
import com.flavors.exception.IdentityUnavailableException;
import com.flavors.repository.AppUserRepository;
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
    private final AppUserRepository users;
    private final TransactionTemplate tx;

    RegistrationActivation(IdentityClient identity, AppUserRepository users, TransactionTemplate tx) {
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
        return users.findById(userId).map(user -> user.getStatus() == UserStatus.ACTIVE).orElse(false);
    }
}
