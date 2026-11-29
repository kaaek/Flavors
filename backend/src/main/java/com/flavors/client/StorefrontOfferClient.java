package com.flavors.client;

import com.flavors.contracts.internal.v1.InternalOffersV1;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.server.ResponseStatusException;

@Component
public class StorefrontOfferClient {

    private final RestClient http;

    public StorefrontOfferClient(@Value("${flavors.offer.base-url}") String baseUrl,
                                 @Value("${flavors.internal.key:}") String key) {
        var factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(3)).build());
        factory.setReadTimeout(Duration.ofSeconds(10));
        this.http = RestClient.builder().baseUrl(baseUrl).requestFactory(factory)
                .defaultHeader(InternalOffersV1.KEY_HEADER, key).build();
    }

    public List<InternalOffersV1.LiveOffer> listLiveForCreator(long creatorId) {
        InternalOffersV1.StorefrontOffers result;
        try {
            result = http.get().uri(InternalOffersV1.STOREFRONT_PATH, creatorId).retrieve()
                    .body(InternalOffersV1.StorefrontOffers.class);
        } catch (RestClientException e) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Offers are temporarily unavailable.", e);
        }
        if (result == null || result.offers() == null) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Offers are temporarily unavailable.");
        }
        return result.offers();
    }
}
