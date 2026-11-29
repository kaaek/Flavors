package com.flavors.controller;

import com.flavors.contracts.internal.v1.InternalOffersV1;
import com.flavors.platform.web.ProblemException;
import com.flavors.service.OfferService;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class InternalOfferController {

    private final OfferService offers;
    private final byte[] key;

    public InternalOfferController(OfferService offers, @Value("${flavors.internal.key:}") String key) {
        this.offers = offers;
        this.key = key.getBytes(StandardCharsets.UTF_8);
    }

    @GetMapping(InternalOffersV1.STOREFRONT_PATH)
    InternalOffersV1.StorefrontOffers storefront(@PathVariable long creatorId,
            @RequestHeader(value = InternalOffersV1.KEY_HEADER, required = false) String presented) {
        if (key.length == 0) {
            throw new ProblemException(HttpStatus.SERVICE_UNAVAILABLE, "The internal API is not configured.");
        }
        if (presented == null || !MessageDigest.isEqual(key, presented.getBytes(StandardCharsets.UTF_8))) {
            throw new ProblemException(HttpStatus.UNAUTHORIZED, "Missing or wrong internal key.");
        }
        return new InternalOffersV1.StorefrontOffers(offers.listLiveForCreator(creatorId));
    }
}
