package com.flavors.service.impl;

import com.flavors.contracts.internal.v1.InternalOffersV1;
import com.flavors.dto.StorefrontResponse;
import com.flavors.entity.AppUser;
import com.flavors.entity.CreatorProfile;
import com.flavors.enums.UserStatus;
import com.flavors.enums.VerificationStatus;
import com.flavors.repository.AppUserRepository;
import com.flavors.repository.CreatorProfileRepository;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.server.ResponseStatusException;

/** EEC-48: safe, anonymous storefront view using EEC-41's offer eligibility and metadata. */
@Service
public class StorefrontService {
    private final CreatorProfileRepository creators;
    private final AppUserRepository users;
    private final StorefrontOfferClient offers;

    public StorefrontService(CreatorProfileRepository creators, AppUserRepository users, StorefrontOfferClient offers) {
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
        AppUser account = users.findById(profile.getUserId()).orElseThrow(StorefrontService::missing);
        if (profile.getVerificationStatus() != VerificationStatus.APPROVED
                || account.getStatus() != UserStatus.ACTIVE
                || profile.getStorefrontSlug() == null) {
            throw missing();
        }
        return new StorefrontResponse(profile.getDisplayName(), profile.getBio(), profile.getFoodCategory(),
                profile.getLocation(), profile.getStorefrontSlug(), offers.listLiveForCreator(profile.getUserId()));
    }

    private static ResponseStatusException missing() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "Storefront not found");
    }

    /** Temporary client kept with this storefront so the creator extraction removes both together. */
    @Component
    static class StorefrontOfferClient {
        private final RestClient http;

        StorefrontOfferClient(@Value("${FLAVORS_OFFER_URL:http://offer:8080}") String baseUrl,
                              @Value("${flavors.internal.key:}") String key) {
            var factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(3)).build());
            factory.setReadTimeout(Duration.ofSeconds(10));
            this.http = RestClient.builder().baseUrl(baseUrl).requestFactory(factory)
                    .defaultHeader(InternalOffersV1.KEY_HEADER, key).build();
        }

        List<StorefrontResponse.LiveOffer> listLiveForCreator(long creatorId) {
            InternalOffersV1.StorefrontOffers result;
            try {
                result = http.get().uri(InternalOffersV1.STOREFRONT_PATH, creatorId).retrieve()
                        .body(InternalOffersV1.StorefrontOffers.class);
            } catch (RestClientException e) {
                throw unavailable(e);
            }
            if (result == null || result.offers() == null) {
                throw unavailable(null);
            }
            return result.offers().stream().map(StorefrontOfferClient::publicOffer).toList();
        }

        private static StorefrontResponse.LiveOffer publicOffer(InternalOffersV1.LiveOffer offer) {
            List<StorefrontResponse.Location> locations = offer.branches().stream()
                    .map(branch -> new StorefrontResponse.Location(branch.name(), branch.location()))
                    .toList();
            return new StorefrontResponse.LiveOffer(offer.id(), offer.restaurant(), offer.discountPercent(),
                    offer.expiresOn(), offer.validDays(), offer.validFrom(), offer.validTo(),
                    offer.minPurchaseCents(), offer.perPersonLimit(), locations);
        }

        private static ResponseStatusException unavailable(Exception cause) {
            return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "Offers are temporarily unavailable.", cause);
        }
    }
}
