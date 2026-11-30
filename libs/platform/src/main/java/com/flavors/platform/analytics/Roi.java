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

    /**
     * Cost per redemption (FR-F13.4), rounded half up to the cent. Null with no redemption, so the screen shows a
     * dash.
     */
    public static Long costPerRedemptionCents(long costCents, long redemptions) {
        return redemptions == 0 ? null : divideHalfUp(costCents, redemptions);
    }

    /**
     * One branch's cost (FR-F13.5): its own discounts plus its share of what the brand paid for the creator. The creator
     * is paid once for the whole campaign, so the price left after any refund ({@code agreed price - refunded}) is split
     * across the branches in proportion to their redemptions: a branch with 3 of the 5 redemptions carries 3/5 of it.
     * Each share is rounded half up to the cent, so the shares can add up to a few cents more or less than the price.
     */
    public static long branchCostCents(long paidPriceCents, long branchRedemptions, long totalRedemptions,
                                       long branchDiscountCents) {
        long share = totalRedemptions == 0 ? 0 : divideHalfUp(paidPriceCents * branchRedemptions, totalRedemptions);
        return share + branchDiscountCents;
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

    private static long divideHalfUp(long dividend, long divisor) {
        return BigDecimal.valueOf(dividend).divide(BigDecimal.valueOf(divisor), 0, RoundingMode.HALF_UP)
                .longValueExact();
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
