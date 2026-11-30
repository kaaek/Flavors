package com.flavors.platform.analytics;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * Return on investment of a campaign, as agreed with the customer:
 * {@code ROI = (attributed revenue - cost) / cost}, where the revenue is the bills before the
 * discount and the cost is the agreed price plus the discounts given. Amounts are integer cents.
 * When the brand was refunded (a cancellation, a removal or a dispute settlement) the cost is adjusted:
 * {@code (agreed price - cents refunded) + discounts}. A full refund leaves nothing the brand paid for the
 * creator, so there is no ROI to show.
 * Every screen that shows an ROI uses this class, so they can never disagree.
 */
public final class Roi {

    private Roi() {
    }

    public static BigDecimal campaignPercent(long redemptions, long revenueCents, long agreedPriceCents,
                                             long discountCents) {
        return campaignPercent(redemptions, revenueCents, agreedPriceCents, 0, discountCents);
    }

    /**
     * Campaign ROI on the adjusted cost. Null with no redemption, or when the whole agreed price was
     * refunded (the brand paid nothing, so the discounts alone are not a cost to measure against).
     */
    public static BigDecimal campaignPercent(long redemptions, long revenueCents, long agreedPriceCents,
                                             long refundedCents, long discountCents) {
        if (redemptions == 0 || isFullyRefunded(agreedPriceCents, refundedCents)) {
            return null;
        }
        return percent(revenueCents, cost(agreedPriceCents, refundedCents, discountCents));
    }

    /** The adjusted cost: {@code (agreed price - refunded) + discounts}. */
    public static long cost(long agreedPriceCents, long refundedCents, long discountCents) {
        return agreedPriceCents - refundedCents + discountCents;
    }

    /** True when something was refunded and none of the agreed price is left. */
    public static boolean isFullyRefunded(long agreedPriceCents, long refundedCents) {
        return refundedCents > 0 && refundedCents >= agreedPriceCents;
    }

    /**
     * Cents refunded to the brand, from what the campaign already records. {@code REFUNDED} is the full
     * agreed price; {@code SPLIT} is the agreed price minus the creator's share (rounded half up, as the
     * dispute settlement computes it); {@code RELEASED} or no outcome yet is nothing.
     */
    public static long refundedCents(String moneyOutcome, long agreedPriceCents, Integer creatorSharePercent) {
        if ("REFUNDED".equals(moneyOutcome)) {
            return agreedPriceCents;
        }
        if ("SPLIT".equals(moneyOutcome) && creatorSharePercent != null) {
            long share = BigDecimal.valueOf(agreedPriceCents)
                    .multiply(BigDecimal.valueOf(creatorSharePercent))
                    .divide(BigDecimal.valueOf(100), 0, RoundingMode.HALF_UP).longValueExact();
            return agreedPriceCents - share;
        }
        return 0;
    }

    /**
     * ROI as a percentage with one decimal, rounded half up: 150.0 means the revenue was 2.5 times
     * the cost. It can be negative. Returns null when there is nothing to measure against
     * (a cost that is zero or less), so the screen shows a dash.
     */
    public static BigDecimal percent(long revenueCents, long costCents) {
        if (costCents <= 0) {
            return null;
        }
        return BigDecimal.valueOf(revenueCents - costCents)
                .multiply(BigDecimal.valueOf(100))
                .divide(BigDecimal.valueOf(costCents), 1, RoundingMode.HALF_UP);
    }
}
