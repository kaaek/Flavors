package com.flavors.service.impl;

import com.flavors.dto.CreatorRegistrationRequest;
import com.flavors.dto.CreatorRegistrationResponse;
import com.flavors.dto.SocialAccountRegistrationRequest;
import com.flavors.entity.CreatorProfile;
import com.flavors.entity.SocialAccount;
import com.flavors.exception.DuplicateEmailException;
import com.flavors.exception.ValidationFailedException;
import com.flavors.platform.audit.AuditLogger;
import com.flavors.platform.security.Role;
import com.flavors.repository.CreatorProfileRepository;
import com.flavors.repository.IdentityRegistrationReadRepository;
import com.flavors.repository.SocialAccountRepository;
import com.flavors.service.CreatorRegistrationService;
import com.flavors.service.IdentityClient;
import java.util.List;
import java.util.Map;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class CreatorRegistrationServiceImpl implements CreatorRegistrationService {

    private final IdentityRegistrationReadRepository users;
    private final CreatorProfileRepository creators;
    private final SocialAccountRepository socialAccounts;
    private final IdentityClient identity;
    private final AuditLogger auditLogger;
    private final TransactionTemplate tx;
    private final RegistrationActivation activation;

    public CreatorRegistrationServiceImpl(IdentityRegistrationReadRepository users, CreatorProfileRepository creators,
                                          SocialAccountRepository socialAccounts, IdentityClient identity,
                                          AuditLogger auditLogger, TransactionTemplate tx,
                                          RegistrationActivation activation) {
        this.users = users;
        this.creators = creators;
        this.socialAccounts = socialAccounts;
        this.identity = identity;
        this.auditLogger = auditLogger;
        this.tx = tx;
        this.activation = activation;
    }

    /**
     * Identity creates a PENDING_PROFILE account. The profile and social accounts commit in a local
     * transaction before activation. A failed profile transaction triggers pending-account cleanup.
     */
    @Override
    @Transactional(propagation = Propagation.NEVER)
    public CreatorRegistrationResponse register(CreatorRegistrationRequest request) {
        // These two rules span several fields, so the annotations on the request can't check them (EX-F19.1.1, EX-F19.1.3).
        if (request.priceMinCents() > request.priceMaxCents()) {
            throw new ValidationFailedException("priceMinCents", "Minimum price can't be above the maximum price.");
        }
        if (request.socialAccounts() == null || request.socialAccounts().isEmpty()) {
            throw new ValidationFailedException("socialAccounts", "Connect at least one social account.");
        }

        String email = request.email().trim();
        if (users.emailExists(email)) {
            throw new DuplicateEmailException();
        }

        // The case-insensitive unique email index in identity also protects concurrent registrations.
        IdentityClient.CreatedUser user = identity.createPending(email, request.password(), Role.CREATOR);
        CreatorProfile profile;
        try {
            profile = tx.execute(status -> {
                // A new profile starts as PENDING_APPROVAL: not verified, not searchable, no storefront (FR-F19.4).
                CreatorProfile created = new CreatorProfile(user.id(), request.name().trim(),
                        request.foodCategory().trim(), request.location().trim(),
                        request.priceMinCents(), request.priceMaxCents());
                if (request.bio() != null && !request.bio().isBlank()) {
                    created.updateDetails(request.bio().trim(), created.getFoodCategory(), created.getLocation(),
                            created.getPriceMinCents(), created.getPriceMaxCents());
                }
                // Flushed now because social_account has a foreign key to this row.
                creators.saveAndFlush(created);

                List<SocialAccount> accounts = request.socialAccounts().stream()
                        .map(account -> toEntity(user.id(), account))
                        .toList();
                try {
                    socialAccounts.saveAllAndFlush(accounts);
                } catch (DataIntegrityViolationException exception) {
                    // One platform account can't belong to two creators (unique platform + external id in V2).
                    throw new ValidationFailedException("socialAccounts",
                            "This social account is already connected to another creator.");
                }

                auditLogger.record("CREATOR_REGISTERED", "app_user", user.id(),
                        Map.of("socialAccountCount", accounts.size()));
                return created;
            });
        } catch (RuntimeException exception) {
            identity.deletePending(user.id());
            throw exception;
        }
        activation.activate(user.id(), () -> {
            socialAccounts.deleteAll(socialAccounts.findByCreatorId(user.id()));
            creators.deleteById(user.id());
        });
        return new CreatorRegistrationResponse(user.id(), user.email(), user.role(), profile.getVerificationStatus());
    }

    private static SocialAccount toEntity(Long creatorId, SocialAccountRegistrationRequest account) {
        return new SocialAccount(creatorId, account.platform().trim().toLowerCase(), account.externalId().trim());
    }
}
