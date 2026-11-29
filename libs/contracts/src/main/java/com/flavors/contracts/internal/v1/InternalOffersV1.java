package com.flavors.contracts.internal.v1;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.List;

/** Read-only offer data over the internal network, guarded by the shared internal API key. */
public final class InternalOffersV1 {

    public static final String KEY_HEADER = InternalUsersV1.KEY_HEADER;
    public static final String STOREFRONT_PATH = "/internal/offers/v1/storefront/{creatorId}";
    public static final String REDEMPTION_TOTALS_PATH = "/internal/offers/v1/campaigns/{campaignId}/redemption-totals";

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
}
