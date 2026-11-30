package com.flavors.controller;

import com.flavors.contracts.internal.v1.InternalOffersV1;
import com.flavors.platform.web.ProblemException;
import com.flavors.repository.RedemptionRepository;
import com.flavors.service.OfferService;
import com.flavors.service.impl.RedemptionDetailsService;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class InternalOfferController {

    private final OfferService offers;
    private final RedemptionRepository redemptions;
    private final RedemptionDetailsService redemptionDetails;
    private final byte[] key;

    public InternalOfferController(OfferService offers, RedemptionRepository redemptions,
                                   RedemptionDetailsService redemptionDetails,
                                   @Value("${flavors.internal.key:}") String key) {
        this.offers = offers;
        this.redemptions = redemptions;
        this.redemptionDetails = redemptionDetails;
        this.key = key.getBytes(StandardCharsets.UTF_8);
    }

    @GetMapping(InternalOffersV1.STOREFRONT_PATH)
    InternalOffersV1.StorefrontOffers storefront(@PathVariable long creatorId,
            @RequestHeader(value = InternalOffersV1.KEY_HEADER, required = false) String presented) {
        requireKey(presented);
        return new InternalOffersV1.StorefrontOffers(offers.listLiveForCreator(creatorId));
    }

    @GetMapping(InternalOffersV1.REDEMPTION_TOTALS_PATH)
    InternalOffersV1.RedemptionTotals redemptionTotals(@PathVariable long campaignId,
            @RequestHeader(value = InternalOffersV1.KEY_HEADER, required = false) String presented) {
        requireKey(presented);
        return redemptions.totalsByCampaign(List.of(campaignId)).stream().findFirst()
                .map(totals -> new InternalOffersV1.RedemptionTotals(
                        totals.getRedemptions(), totals.getRevenueCents(), totals.getDiscountCents()))
                .orElseGet(() -> new InternalOffersV1.RedemptionTotals(0, 0, 0));
    }

    /** For the brand's campaign results (EEC-51). Campaign checks that the campaign is the brand's before calling. */
    @GetMapping(InternalOffersV1.REDEMPTION_DETAILS_PATH)
    InternalOffersV1.RedemptionDetails redemptionDetails(@PathVariable long campaignId,
            @RequestHeader(value = InternalOffersV1.KEY_HEADER, required = false) String presented) {
        requireKey(presented);
        return redemptionDetails.details(campaignId);
    }

    private void requireKey(String presented) {
        if (key.length == 0) {
            throw new ProblemException(HttpStatus.SERVICE_UNAVAILABLE, "The internal API is not configured.");
        }
        if (presented == null || !MessageDigest.isEqual(key, presented.getBytes(StandardCharsets.UTF_8))) {
            throw new ProblemException(HttpStatus.UNAUTHORIZED, "Missing or wrong internal key.");
        }
    }
}
