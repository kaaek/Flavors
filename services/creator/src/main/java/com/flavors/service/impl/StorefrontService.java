package com.flavors.service.impl;

import com.flavors.client.StorefrontOfferClient;
import com.flavors.dto.StorefrontResponse;
import com.flavors.entity.CreatorProfile;
import com.flavors.enums.VerificationStatus;
import com.flavors.exception.StorefrontNotFoundException;
import com.flavors.repository.CreatorProfileRepository;
import com.flavors.repository.IdentityRegistrationReadRepository;
import java.util.function.Supplier;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Creator owns storefront visibility and profile data; offer owns live-offer eligibility.
 *
 * <p>Not transactional as a whole: the profile is loaded and validated in a short read-only transaction, and the
 * offer service is called after it has ended, so a slow offer service never pins a database connection.
 */
@Service
public class StorefrontService {
    private final CreatorProfileRepository creators;
    private final IdentityRegistrationReadRepository users;
    private final StorefrontOfferClient offers;
    private final TransactionTemplate readOnly;

    public StorefrontService(CreatorProfileRepository creators, IdentityRegistrationReadRepository users,
                             StorefrontOfferClient offers, PlatformTransactionManager transactions) {
        this.creators = creators;
        this.users = users;
        this.offers = offers;
        this.readOnly = new TransactionTemplate(transactions);
        this.readOnly.setReadOnly(true);
    }

    public StorefrontResponse publicStorefront(String slug) {
        if (slug == null || !slug.matches("[a-z0-9-]{1,80}")) throw missing();
        return view(() -> creators.findByStorefrontSlug(slug).orElseThrow(StorefrontService::missing));
    }

    public StorefrontResponse ownStorefront(long userId) {
        return view(() -> creators.findById(userId).orElseThrow(StorefrontService::missing));
    }

    private StorefrontResponse view(Supplier<CreatorProfile> load) {
        Visible visible = readOnly.execute(status -> {
            CreatorProfile profile = load.get();
            String accountStatus = users.statusOf(profile.getUserId()).orElseThrow(StorefrontService::missing);
            if (profile.getVerificationStatus() != VerificationStatus.APPROVED
                    || !"ACTIVE".equals(accountStatus)
                    || profile.getStorefrontSlug() == null) {
                throw missing();
            }
            return new Visible(profile.getUserId(), profile.getDisplayName(), profile.getBio(),
                    profile.getFoodCategory(), profile.getLocation(), profile.getStorefrontSlug());
        });
        // Outside the transaction: this is an HTTP call that can take seconds.
        return new StorefrontResponse(visible.displayName(), visible.bio(), visible.foodCategory(),
                visible.location(), visible.slug(), offers.listLiveForCreator(visible.userId()));
    }

    private record Visible(long userId, String displayName, String bio, String foodCategory, String location,
                           String slug) {
    }

    private static StorefrontNotFoundException missing() {
        return new StorefrontNotFoundException();
    }
}
