package com.flavors.client;

import com.flavors.contracts.internal.v1.InternalOffersV1;
import com.flavors.dto.StorefrontResponse;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.server.ResponseStatusException;

/** Creator only composes the public storefront; live-offer selection belongs to offer. */
@Component
public class StorefrontOfferClient {
    private final RestClient http;
    private final boolean configured;

    @Autowired
    public StorefrontOfferClient(@Value("${flavors.offer.base-url}") String baseUrl,
                                 @Value("${flavors.offer.internal-key:}") String key) {
        this(newClient(baseUrl, key), key != null && !key.isBlank());
    }

    // Package-visible for deterministic MockRestServiceServer tests.
    StorefrontOfferClient(RestClient http, boolean configured) {
        this.http = http;
        this.configured = configured;
    }

    private static RestClient newClient(String baseUrl, String key) {
        var factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(3)).build());
        factory.setReadTimeout(Duration.ofSeconds(10));
        return RestClient.builder().baseUrl(baseUrl).requestFactory(factory)
                .defaultHeader(InternalOffersV1.KEY_HEADER, key == null ? "" : key).build();
    }

    public List<StorefrontResponse.LiveOffer> listLiveForCreator(long creatorId) {
        if (!configured) {
            throw unavailable(null);
        }
        InternalOffersV1.StorefrontOffers response;
        try {
            response = http.get().uri(InternalOffersV1.STOREFRONT_PATH, creatorId)
                    .retrieve().body(InternalOffersV1.StorefrontOffers.class);
        } catch (RestClientException e) {
            throw unavailable(e);
        }
        if (response == null || response.offers() == null) {
            throw unavailable(null);
        }
        return response.offers().stream().map(StorefrontOfferClient::publicOffer).toList();
    }

    private static StorefrontResponse.LiveOffer publicOffer(InternalOffersV1.LiveOffer offer) {
        List<StorefrontResponse.Location> locations = offer.branches() == null ? List.of() :
                offer.branches().stream()
                        .map(b -> new StorefrontResponse.Location(b.name(), b.location()))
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
