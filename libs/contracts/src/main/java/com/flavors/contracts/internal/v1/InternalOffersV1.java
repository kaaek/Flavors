package com.flavors.contracts.internal.v1;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

/** Read-only offer data over the internal network, guarded by the shared internal API key. */
public final class InternalOffersV1 {

    public static final String KEY_HEADER = InternalUsersV1.KEY_HEADER;
    public static final String STOREFRONT_PATH = "/internal/offers/v1/storefront/{creatorId}";
    public static final String REDEMPTION_TOTALS_PATH = "/internal/offers/v1/campaigns/{campaignId}/redemption-totals";
    public static final String REDEMPTION_DETAILS_PATH =
            "/internal/offers/v1/campaigns/{campaignId}/redemption-details";

    private InternalOffersV1() {
    }

    public record StorefrontOffers(List<LiveOffer> offers) {
    }

    public record LiveOffer(long id, String restaurant, int discountPercent, LocalDate expiresOn,
                            List<DayOfWeek> validDays, String validFrom, String validTo,
                            long minPurchaseCents, int perPersonLimit, List<Location> branches) {
    }

    public record Location(String name, String location) {
    }

    /** The sum of bills before discounts, plus the discount total for campaign ROI. */
    public record RedemptionTotals(long redemptions, long revenueCents, long discountCents) {
    }

    /**
     * What the brand sees under its campaign's results (EEC-51): the QR codes issued for the offer, the totals of each
     * branch that has redemptions, and the latest redemptions (at most 50, newest first).
     */
    public record RedemptionDetails(long qrCodesIssued, List<BranchTotal> branches, List<RedemptionRow> recent) {
    }

    /** One branch's redemptions: the count, the bills before discount and the discounts given. */
    public record BranchTotal(long branchId, String branchName, long redemptions, long revenueCents,
                              long discountCents) {
    }

    /** One redemption. The diner's phone number is always masked (NF-14); the full number never leaves offer. */
    public record RedemptionRow(Instant redeemedAt, long branchId, String branchName, long billCents,
                                long discountCents, String maskedPhone) {
    }
}
