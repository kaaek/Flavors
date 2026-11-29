package com.flavors.service.impl;

import com.flavors.client.StorefrontOfferClient;
import com.flavors.dto.StorefrontResponse;
import com.flavors.entity.CreatorProfile;
import com.flavors.enums.VerificationStatus;
import com.flavors.repository.CreatorProfileRepository;
import com.flavors.repository.IdentityRegistrationReadRepository;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/** Creator owns storefront visibility and profile data; offer owns live-offer eligibility. */
@Service
@Transactional(readOnly = true)
public class StorefrontService {
    private final CreatorProfileRepository creators;
    private final IdentityRegistrationReadRepository users;
    private final StorefrontOfferClient offers;

    public StorefrontService(CreatorProfileRepository creators, IdentityRegistrationReadRepository users,
                             StorefrontOfferClient offers) {
        this.creators = creators;
        this.users = users;
        this.offers = offers;
    }

    public StorefrontResponse publicStorefront(String slug) {
        if (slug == null || !slug.matches("[a-z0-9-]{1,80}")) throw missing();
        return view(creators.findByStorefrontSlug(slug).orElseThrow(StorefrontService::missing));
    }

    public StorefrontResponse ownStorefront(long userId) {
        return view(creators.findById(userId).orElseThrow(StorefrontService::missing));
    }

    private StorefrontResponse view(CreatorProfile profile) {
        String status = users.statusOf(profile.getUserId()).orElseThrow(StorefrontService::missing);
        if (profile.getVerificationStatus() != VerificationStatus.APPROVED
                || !"ACTIVE".equals(status)
                || profile.getStorefrontSlug() == null) {
            throw missing();
        }
        return new StorefrontResponse(profile.getDisplayName(), profile.getBio(), profile.getFoodCategory(),
                profile.getLocation(), profile.getStorefrontSlug(), offers.listLiveForCreator(profile.getUserId()));
    }

    private static ResponseStatusException missing() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "Storefront not found");
    }
}
