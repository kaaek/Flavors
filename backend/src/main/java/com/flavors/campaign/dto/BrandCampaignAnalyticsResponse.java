package com.flavors.campaign.dto;

import com.flavors.campaign.api.CampaignStatus;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

/**
 * The brand's results for one campaign (UC-F13.1). Money is in cents. {@code creator} and {@code agreedPriceCents} are
 * null until there is one; cost per redemption and ROI are null with no redemption, and the page shows a dash.
 */
public record BrandCampaignAnalyticsResponse(
        long campaignId,
        String name,
        CampaignStatus status,
        Creator creator,
        Long agreedPriceCents,
        Engagement engagement,
        Results results,
        List<Branch> branches,
        List<Redemption> recentRedemptions) {

    /** A row of the campaign list. {@code past} is true once the campaign is over (FR-F13.7). */
    public record Summary(long id, String name, CampaignStatus status, String creatorName, boolean past,
                          Instant updatedAt) {
    }

    public record Creator(long id, String displayName) {
    }

    /** Campaign-level only: posts are not tied to a branch. {@code lastUpdatedAt} is null while no post is linked. */
    public record Engagement(long views, long likes, long comments, long shares, Instant lastUpdatedAt,
                             boolean accountConnected) {
    }

    /**
     * {@code costCents} is the adjusted cost of the shared {@code Roi}: (agreed price - refunded) + discounts.
     * {@code refunded} is true when the whole price went back to the brand; there is then no ROI (same as EEC-52).
     */
    public record Results(long redemptions, long revenueCents, long discountCents, long costCents,
                          Long costPerRedemptionCents, BigDecimal roiPercent, long qrCodesIssued, boolean refunded) {
    }

    /** One branch with redemptions; its cost includes its share of the creator's price that was not refunded. */
    public record Branch(long branchId, String name, long redemptions, long revenueCents, long discountCents,
                         long costCents, Long costPerRedemptionCents, BigDecimal roiPercent) {
    }

    /** One redemption; {@code phone} is masked by the offer service (NF-14). */
    public record Redemption(Instant redeemedAt, String branchName, long billCents, long discountCents,
                             String phone) {
    }
}
