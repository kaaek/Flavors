package com.flavors.platform.analytics;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class RoiTest {

    @Test
    void campaignRoiUsesAgreedPriceAndDiscountsAndNeedsARedemption() {
        assertThat(Roi.campaignPercent(5, 50_000, 20_000, 10_000)).isEqualByComparingTo("66.7");
        assertThat(Roi.campaignPercent(0, 0, 20_000, 0)).isNull();
    }

    @Test
    void isRevenueMinusCostOverCostAsAPercentage() {
        // Cost 60 000, revenue 150 000: (150 000 - 60 000) / 60 000 = 1.5.
        assertThat(Roi.percent(150_000, 60_000)).isEqualByComparingTo("150.0");
    }

    @Test
    void isZeroWhenTheRevenueEqualsTheCost() {
        assertThat(Roi.percent(60_000, 60_000)).isEqualByComparingTo("0.0");
    }

    @Test
    void canBeNegative() {
        // (10 000 - 51 000) / 51 000 = -0.80392...
        assertThat(Roi.percent(10_000, 51_000)).isEqualByComparingTo("-80.4");
    }

    @Test
    void roundsHalfUpToOneDecimal() {
        // (10 005 - 10 000) / 10 000 = 0.05 %, which is 0.1 when rounded half up.
        assertThat(Roi.percent(10_005, 10_000)).isEqualByComparingTo("0.1");
    }

    @Test
    void isNullWhenThereIsNoCostToMeasureAgainst() {
        assertThat(Roi.percent(10_000, 0)).isNull();
        assertThat(Roi.percent(10_000, -5)).isNull();
    }

    @Test
    void refundedCentsFollowTheMoneyOutcome() {
        assertThat(Roi.refundedCents(null, 20_000, null)).isZero();
        assertThat(Roi.refundedCents("RELEASED", 20_000, null)).isZero();
        assertThat(Roi.refundedCents("REFUNDED", 20_000, null)).isEqualTo(20_000);
        // Creator share 70 % of 20 000 = 14 000, so 6 000 went back to the brand.
        assertThat(Roi.refundedCents("SPLIT", 20_000, 70)).isEqualTo(6_000);
        // Share rounds half up (15 % of 10 = 1.5 -> 2), the refund is the rest.
        assertThat(Roi.refundedCents("SPLIT", 10, 15)).isEqualTo(8);
    }

    @Test
    void noRefundKeepsTheFullCost() {
        assertThat(Roi.cost(20_000, 0, 10_000)).isEqualTo(30_000);
        assertThat(Roi.campaignPercent(5, 50_000, 20_000, 0, 10_000)).isEqualByComparingTo("66.7");
    }

    @Test
    void partialRefundLowersTheCost() {
        // Cost (20 000 - 6 000) + 10 000 = 24 000: (50 000 - 24 000) / 24 000 = 108.3 %.
        assertThat(Roi.cost(20_000, 6_000, 10_000)).isEqualTo(24_000);
        assertThat(Roi.campaignPercent(5, 50_000, 20_000, 6_000, 10_000)).isEqualByComparingTo("108.3");
    }

    @Test
    void fullRefundHasNoRoiEvenWithDiscounts() {
        assertThat(Roi.isFullyRefunded(20_000, 20_000)).isTrue();
        assertThat(Roi.campaignPercent(5, 50_000, 20_000, 20_000, 10_000)).isNull();
    }

    @Test
    void zeroCostHasNoRoi() {
        assertThat(Roi.isFullyRefunded(0, 0)).isFalse();
        assertThat(Roi.campaignPercent(5, 50_000, 0, 0, 0)).isNull();
    }
}
