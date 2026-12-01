package com.flavors.campaign.service;

import static com.flavors.campaign.service.BrandCampaignAnalyticsService.isPast;
import static org.assertj.core.api.Assertions.assertThat;

import com.flavors.campaign.api.CampaignStatus;
import com.flavors.campaign.entity.Campaign.MoneyOutcome;
import com.flavors.campaign.enums.CancellationOutcome;
import com.flavors.campaign.enums.DisputeStatus;
import com.flavors.platform.analytics.Roi;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class BrandCampaignAnalyticsServiceTest {

    // TC-F13.1.1 with the shared Roi (the arithmetic itself is tested in RoiTest).
    @Test
    void tcF1311PriceTwoHundredTwentyPercentOfferFiveHundredDollarBills() {
        long revenue = 5 * 10_000;
        long discounts = 5 * 2_000;
        long cost = Roi.cost(20_000, 0, discounts);

        assertThat(cost).isEqualTo(30_000);
        assertThat(Roi.costPerRedemptionCents(cost, 5)).isEqualTo(6_000);
        assertThat(Roi.campaignPercent(5, revenue, 20_000, 0, discounts)).isEqualByComparingTo("66.7");
    }

    @ParameterizedTest
    @EnumSource(value = CampaignStatus.class,
            names = {"COMPLETED", "CANCELLED", "EXPIRED", "REJECTED", "DECLINED", "REMOVED"})
    void overCampaignsArePast(CampaignStatus status) {
        assertThat(isPast(status, null, null, null)).isTrue();
    }

    @ParameterizedTest
    @EnumSource(value = CampaignStatus.class, names = {"AWAITING_CREATOR_RESPONSE", "COUNTERED", "AWAITING_PAYMENT",
            "ACTIVE", "PROOF_SUBMITTED", "CORRECTIONS_REQUESTED", "DISPUTED"})
    void runningCampaignsAreNotPast(CampaignStatus status) {
        assertThat(isPast(status, null, null, null)).isFalse();
    }

    @Test
    void anOpenDisputeIsNeverPastAndADecidedOneIs() {
        assertThat(isPast(CampaignStatus.DISPUTED, null, DisputeStatus.OPEN, CancellationOutcome.DISPUTE_OPENED))
                .isFalse();
        assertThat(isPast(CampaignStatus.DISPUTED, null, DisputeStatus.DECIDED, null)).isTrue();
        assertThat(isPast(CampaignStatus.COMPLETED, MoneyOutcome.SPLIT, DisputeStatus.DECIDED, null)).isTrue();
    }

    @Test
    void releasedOrRefundedMoneyIsPast() {
        assertThat(isPast(CampaignStatus.COMPLETED, MoneyOutcome.RELEASED, null, null)).isTrue();
        assertThat(isPast(CampaignStatus.CANCELLED, MoneyOutcome.REFUNDED, null, CancellationOutcome.FULL_REFUND))
                .isTrue();
        assertThat(isPast(CampaignStatus.CANCELLED, null, null, CancellationOutcome.FULL_REFUND)).isTrue();
    }
}
