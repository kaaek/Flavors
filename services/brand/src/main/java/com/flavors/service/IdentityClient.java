package com.flavors.service;

import com.flavors.platform.security.Role;

/**
 * The identity service's internal user API, as the registration flows use it (docs/Architecture.md, "Identity
 * service"). Identity is the only writer of accounts: registration asks it to create the account as
 * {@code PENDING_PROFILE}, writes the brand or creator profile itself, then asks identity to activate the
 * account; if the profile cannot be written it asks identity to delete the pending account.
 */
public interface IdentityClient {

    /** @param id the new account's id; its status is {@code PENDING_PROFILE} */
    record CreatedUser(long id, String email, Role role) { }

    /**
     * @throws com.flavors.exception.DuplicateEmailException when the email is already taken
     * @throws com.flavors.exception.IdentityUnavailableException when identity cannot be reached
     */
    CreatedUser createPending(String email, String password, Role role);

    /** Turns the pending account into an active one; calling it again is harmless. */
    void activate(long userId);

    /** Best effort: removes the pending account after a failed registration; never throws. */
    void deletePending(long userId);
}
