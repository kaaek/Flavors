package com.flavors.repository;

import java.math.BigDecimal;

/** One row of the creator search query, before it is turned into the API object. */
public record CreatorSearchRow(
        long creatorId,
        String displayName,
        String foodCategory,
        String location,
        String platform,
        Long followers,
        BigDecimal engagementRate,
        long priceMinCents,
        long priceMaxCents,
        String storefrontSlug,
        boolean saved,
        PreviousResults previous) {

    /**
     * Totals over the creator's completed campaigns, in cents; null for a creator with none
     * (FR-F2.5: shown as '—').
     */
    public record PreviousResults(long redemptions, long revenueCents, long agreedCents, long refundedCents,
                                  long discountCents) {
    }
}
