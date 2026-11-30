package com.flavors.service.impl;

import com.flavors.entity.OfferClaim;
import com.flavors.entity.Redemption;
import com.flavors.exception.ScanRejectedException;
import com.flavors.exception.ScanRejectedException.Reason;
import com.flavors.platform.web.ProblemException;
import com.flavors.repository.OfferBrandReader;
import com.flavors.repository.OfferCampaignStatusRepository;
import com.flavors.repository.OfferClaimRepository;
import com.flavors.repository.OfferRepository;
import com.flavors.repository.RedemptionRepository;
import com.flavors.repository.ScanFailureRepository;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class RedemptionService {
    private final OfferBrandReader brands;
    private final OfferCampaignStatusRepository campaigns;
    private final OfferClaimRepository claims;
    private final OfferRepository offers;
    private final RedemptionRepository redemptions;
    private final ScanFailureRepository failures;
    private final Clock clock;
    private final ZoneId zone;

    public RedemptionService(OfferBrandReader brands, OfferCampaignStatusRepository campaigns,
                             OfferClaimRepository claims, OfferRepository offers, RedemptionRepository redemptions,
                             ScanFailureRepository failures, Clock clock,
                             @Value("${flavors.campaign.zone:Asia/Beirut}") String zone) {
        this.brands = brands;
        this.campaigns = campaigns;
        this.claims = claims;
        this.offers = offers;
        this.redemptions = redemptions;
        this.failures = failures;
        this.clock = clock;
        this.zone = ZoneId.of(zone);
    }

    // Business rejections happen before any redemption writes. Commit their audit row before returning the error.
    @Transactional(isolation = Isolation.READ_COMMITTED, noRollbackFor = ScanRejectedException.class)
    public Confirmation scan(long brandId, Long requestedBranch, String token, Long billCents) {
        Long branchId = ownedBranch(brandId, requestedBranch);
        try {
            require(billCents != null && billCents > 0, Reason.INVALID_BILL);
            require(branchId != null, Reason.WRONG_BRANCH);
            require(OfferClaim.isQrToken(token), Reason.INVALID_TOKEN);
            return redeem(brandId, branchId, token, billCents);
        } catch (ScanRejectedException rejection) {
            failures.record(brandId, branchId, token, billCents != null && billCents > 0 ? billCents : null,
                    rejection.reason(), clock.instant());
            throw rejection;
        }
    }

    /** Checks a decoded code before a bill is available. Only scan() can register a redemption. */
    @Transactional(noRollbackFor = ScanRejectedException.class)
    public void checkCode(long brandId, Long requestedBranch, String token) {
        Long branchId = ownedBranch(brandId, requestedBranch);
        try {
            require(branchId != null, Reason.WRONG_BRANCH);
            require(OfferClaim.isQrToken(token) && claims.findCampaignIdByQrToken(token)
                            .flatMap(campaigns::findById).filter(campaign -> campaign.getBrandId() == brandId)
                            .isPresent(),
                    Reason.INVALID_TOKEN);
        } catch (ScanRejectedException rejection) {
            failures.record(brandId, branchId, token, null, rejection.reason(), clock.instant());
            throw rejection;
        }
    }

    private Long ownedBranch(long brandId, Long requestedBranch) {
        if (!brands.isActiveBrand(brandId)) {
            throw new ProblemException(HttpStatus.FORBIDDEN, "An active restaurant account is required.");
        }
        return requestedBranch != null && brands.ownsBranch(brandId, requestedBranch) ? requestedBranch : null;
    }

    private Confirmation redeem(long brandId, long branchId, String token, long billCents) {
        // Resolve the campaign without loading a claim entity that might go stale while we wait for the lock.
        long campaignId = claims.findCampaignIdByQrToken(token)
                .orElseThrow(() -> new ScanRejectedException(Reason.INVALID_TOKEN));
        var campaign = campaigns.findByIdForUpdate(campaignId)
                .orElseThrow(() -> new ScanRejectedException(Reason.OFFER_NOT_LIVE));
        // Another brand's token must look exactly like an unknown one, so a brand cannot probe for valid tokens.
        require(campaign.getBrandId() == brandId, Reason.INVALID_TOKEN);

        var claim = claims.findByQrToken(token)
                .orElseThrow(() -> new ScanRejectedException(Reason.INVALID_TOKEN));
        var offer = offers.findByCampaignId(campaignId)
                .filter(candidate -> candidate.getId() == claim.getOfferId())
                .orElseThrow(() -> new ScanRejectedException(Reason.INVALID_TOKEN));
        require(claim.getStatus() == OfferClaim.Status.UNUSED, Reason.ALREADY_USED);
        require(offer.isAllBranches() || offer.getBranchIds().contains(branchId), Reason.WRONG_BRANCH);

        Instant now = clock.instant();
        long used = offer.getMaxRedemptions() == null ? 0 : offers.countRedemptions(offer.getId());
        switch (OfferServiceImpl.stateOf(campaign.getStatus(), offer.getExpiresAt(), offer.getMaxRedemptions(),
                used, now)) {
            case LIVE -> { }
            case EXPIRED -> throw new ScanRejectedException(Reason.OFFER_EXPIRED);
            case FULL -> throw new ScanRejectedException(Reason.OFFER_FULL);
            default -> throw new ScanRejectedException(Reason.OFFER_NOT_LIVE);
        }
        require(campaign.getCreatorId() != null && campaigns.isPublicCreator(campaign.getCreatorId()),
                Reason.OFFER_NOT_LIVE);
        require(OfferClaimService.withinSchedule(offer, now, zone), Reason.OUTSIDE_VALID_TIME);
        require(billCents >= offer.getMinPurchaseCents(), Reason.BELOW_MINIMUM);
        require(claims.countByOfferIdAndPhoneHashAndStatus(offer.getId(), claim.getPhoneHash(),
                OfferClaim.Status.REDEEMED) < offer.getPerPersonLimit(), Reason.PERSON_LIMIT_REACHED);

        short percent = offer.getDiscountPercent();
        // Round to the nearest cent, with an exact half-cent rounded up.
        long discount = BigDecimal.valueOf(billCents).multiply(BigDecimal.valueOf(percent))
                .movePointLeft(2).setScale(0, RoundingMode.HALF_UP).longValueExact();
        var redemption = redemptions.save(new Redemption(claim.getId(), offer.getId(), campaignId,
                campaign.getCreatorId(), brandId, branchId, billCents, discount, now));
        claim.markRedeemed();
        return new Confirmation(redemption.getId(), billCents, percent, discount, billCents - discount, now);
    }

    private static void require(boolean condition, Reason reason) {
        if (!condition) {
            throw new ScanRejectedException(reason);
        }
    }

    public record Confirmation(long redemptionId, long billCents, short discountPercent, long discountCents,
                               long finalCents, Instant redeemedAt) {
    }
}
