package com.flavors.service.impl;

import com.flavors.dto.StorefrontResponse;
import com.flavors.entity.CreatorProfile;
import com.flavors.enums.VerificationStatus;
import com.flavors.repository.CreatorProfileRepository;
import com.flavors.repository.IdentityRegistrationReadRepository;
import com.flavors.repository.StorefrontReadRepository;
import com.flavors.repository.StorefrontReadRepository.OfferCandidate;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.List;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/** EEC-48: safe, anonymous storefront view using EEC-41's offer eligibility and metadata. */
@Service
@Transactional(readOnly = true)
public class StorefrontService {
    private static final DateTimeFormatter HOURS = DateTimeFormatter.ofPattern("HH:mm");
    private final CreatorProfileRepository creators;
    private final IdentityRegistrationReadRepository users;
    private final StorefrontReadRepository offers;
    private final Clock clock;
    private final ZoneId zone;

    @Autowired
    public StorefrontService(CreatorProfileRepository creators, IdentityRegistrationReadRepository users,
                             StorefrontReadRepository offers,
                             @Value("${flavors.campaign.zone:Asia/Beirut}") String zone) {
        this(creators, users, offers, Clock.systemUTC(), ZoneId.of(zone));
    }

    /** Clock injection allows deterministic expiry and cap tests. */
    StorefrontService(CreatorProfileRepository creators, IdentityRegistrationReadRepository users,
                      StorefrontReadRepository offers,
                      Clock clock, ZoneId zone) {
        this.creators = creators;
        this.users = users;
        this.offers = offers;
        this.clock = clock;
        this.zone = zone;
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
                || !status.equals("ACTIVE")
                || profile.getStorefrontSlug() == null) {
            throw missing();
        }
        var now = clock.instant();
        List<StorefrontResponse.LiveOffer> live = offers.findPublicCandidates(profile.getUserId(), now).stream()
                .filter(offer -> offer.expiresAt().isAfter(now))
                .filter(offer -> offer.maxRedemptions() == null
                        || offers.countRedemptions(offer.id()) < offer.maxRedemptions())
                .map(this::publicOffer)
                .toList();
        return new StorefrontResponse(profile.getDisplayName(), profile.getBio(), profile.getFoodCategory(),
                profile.getLocation(), profile.getStorefrontSlug(), live);
    }

    private StorefrontResponse.LiveOffer publicOffer(OfferCandidate offer) {
        long brandId = offers.campaignBrandId(offer.campaignId()).orElseThrow(StorefrontService::missing);
        // Only expose branches owned by the campaign's restaurant, never branch IDs of another brand.
        List<StorefrontResponse.Location> locations = offers.offerBranches(brandId, offer.id(), offer.allBranches());
        String restaurant = offers.brandName(brandId).orElse("Restaurant");
        LocalDate expiresOn = LocalDate.ofInstant(offer.expiresAt(), zone).minusDays(1);
        return new StorefrontResponse.LiveOffer(offer.id(), restaurant, offer.discountPercent(), expiresOn,
                daysOf(offer.validDays()),
                offer.validFrom() == null ? null : offer.validFrom().format(HOURS),
                offer.validTo() == null ? null : offer.validTo().format(HOURS),
                offer.minPurchaseCents(), offer.perPersonLimit(), locations);
    }

    /** Offer validity bits run from Monday (1) through Sunday (64). */
    private static List<DayOfWeek> daysOf(short bits) {
        return Arrays.stream(DayOfWeek.values())
                .filter(day -> (bits & (1 << (day.getValue() - 1))) != 0)
                .toList();
    }

    private static ResponseStatusException missing() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "Storefront not found");
    }
}
