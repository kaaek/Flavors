package com.flavors.service.impl;

import com.flavors.dto.ClaimRequest;
import com.flavors.dto.ClaimResponse;
import com.flavors.entity.Offer;
import com.flavors.entity.OfferCampaignStatus;
import com.flavors.entity.OfferClaim;
import com.flavors.enums.OfferState;
import com.flavors.mapper.OfferMapper;
import com.flavors.platform.web.ProblemException;
import com.flavors.repository.OfferCampaignStatusRepository;
import com.flavors.repository.OfferClaimRepository;
import com.flavors.repository.OfferRepository;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class OfferClaimService {
    private final OfferClaimRepository claims;
    private final OfferRepository offers;
    private final OfferCampaignStatusRepository campaignStatuses;
    private final OfferMapper mapper;
    private final ClaimPhonePrivacy privacy;
    private final Clock clock;
    private final ZoneId zone;

    OfferClaimService(OfferClaimRepository claims, OfferRepository offers, OfferCampaignStatusRepository campaignStatuses,
                      OfferMapper mapper, ClaimPhonePrivacy privacy, Clock clock,
                      @Value("${flavors.campaign.zone:Asia/Beirut}") String zone) {
        this.claims = claims;
        this.offers = offers;
        this.campaignStatuses = campaignStatuses;
        this.mapper = mapper;
        this.privacy = privacy;
        this.clock = clock;
        this.zone = ZoneId.of(zone);
    }

    @Transactional
    public ClaimResponse claim(long offerId, ClaimRequest request) {
        if (!request.consentAccepted()) {
            throw new ProblemException(HttpStatus.BAD_REQUEST, "Accept the consent notice to get your QR code.");
        }
        String phone = ClaimPhonePrivacy.normalize(request.phone());
        String hash = privacy.hash(offerId, phone);
        long campaignId = offers.findCampaignId(offerId).orElseThrow(OfferClaimService::missingOffer);
        // Take the same row lock as the event consumer before checking eligibility or touching claims.
        OfferCampaignStatus campaign = campaignStatuses.findByIdForUpdate(campaignId)
                .orElseThrow(OfferClaimService::missingOffer);
        Offer offer = offers.findById(offerId).orElseThrow(OfferClaimService::missingOffer);

        Instant now = clock.instant();
        OfferState state = state(offer, campaign, now);
        if (state != OfferState.LIVE) {
            throw conflict(switch (state) {
                case EXPIRED -> "This offer has expired.";
                case FULL -> "This offer has reached its redemption limit.";
                default -> "This offer is no longer live.";
            });
        }
        if (!publicCreator(campaign)) {
            throw missingOffer();
        }
        if (!withinSchedule(offer, now, zone)) {
            throw conflict("This offer is outside its valid days or hours.");
        }

        if (claims.countByOfferIdAndPhoneHashAndStatus(offerId, hash, OfferClaim.Status.REDEEMED)
                >= offer.getPerPersonLimit()) {
            throw conflict("This phone number has already reached the per-person limit for this offer.");
        }
        OfferClaim claim = claims.findByOfferIdAndPhoneHashAndStatus(offerId, hash, OfferClaim.Status.UNUSED)
                .orElseGet(() -> claims.save(new OfferClaim(offerId, privacy.encrypt(phone), hash,
                        ClaimPhonePrivacy.newToken(), now)));
        return new ClaimResponse(claim.getQrToken(), ClaimResponse.Status.UNUSED,
                mapper.toStorefront(offer, campaign.getBrandId(), zone));
    }

    @Transactional(readOnly = true)
    public ClaimResponse get(String token) {
        if (token == null || !token.matches("[A-Za-z0-9_-]{43}")) {
            throw missingClaim();
        }
        OfferClaim claim = claims.findByQrToken(token).orElseThrow(OfferClaimService::missingClaim);
        Offer offer = offers.findById(claim.getOfferId()).orElseThrow(OfferClaimService::missingClaim);
        OfferCampaignStatus campaign = campaignStatuses.findById(offer.getCampaignId())
                .orElseThrow(OfferClaimService::missingClaim);

        ClaimResponse.Status status;
        if (claim.getStatus() == OfferClaim.Status.REDEEMED) {
            status = ClaimResponse.Status.REDEEMED;
        } else if (state(offer, campaign, clock.instant()) == OfferState.LIVE && publicCreator(campaign)) {
            status = ClaimResponse.Status.UNUSED;
        } else {
            status = ClaimResponse.Status.UNAVAILABLE;
        }
        return new ClaimResponse(null, status, mapper.toStorefront(offer, campaign.getBrandId(), zone));
    }

    static boolean withinSchedule(Offer offer, Instant instant, ZoneId zone) {
        var local = instant.atZone(zone);
        var time = local.toLocalTime();
        return (offer.getValidDays() & (1 << (local.getDayOfWeek().getValue() - 1))) != 0
                && (offer.getValidFrom() == null
                        || (!time.isBefore(offer.getValidFrom()) && time.isBefore(offer.getValidTo())));
    }

    private OfferState state(Offer offer, OfferCampaignStatus campaign, Instant now) {
        long used = offer.getMaxRedemptions() == null ? 0 : offers.countRedemptions(offer.getId());
        return OfferServiceImpl.stateOf(campaign.getStatus(), offer.getExpiresAt(), offer.getMaxRedemptions(), used, now);
    }

    private boolean publicCreator(OfferCampaignStatus campaign) {
        return campaign.getCreatorId() != null && campaignStatuses.isPublicCreator(campaign.getCreatorId());
    }

    private static ProblemException missingOffer() {
        return new ProblemException(HttpStatus.NOT_FOUND, "This offer is not available.");
    }

    private static ProblemException missingClaim() {
        return new ProblemException(HttpStatus.NOT_FOUND, "This claim could not be found.");
    }

    private static ProblemException conflict(String message) {
        return new ProblemException(HttpStatus.CONFLICT, message);
    }
}
