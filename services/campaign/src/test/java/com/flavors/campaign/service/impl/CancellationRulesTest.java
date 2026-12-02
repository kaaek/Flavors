package com.flavors.campaign.service.impl;

import static org.assertj.core.api.Assertions.assertThat;

import com.flavors.campaign.api.CampaignStatus;
import com.flavors.campaign.entity.Campaign;
import com.flavors.campaign.enums.CancellationOutcome;
import com.flavors.campaign.enums.CancellationStage;
import com.flavors.campaign.service.CampaignCancellationService.Side;
import com.flavors.campaign.service.impl.CancellationRules.Kind;
import com.flavors.campaign.service.impl.CancellationRules.Plan;
import java.time.Instant;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.test.util.ReflectionTestUtils;

/** The stage rules of UC-F9.1 (FR-F9.1 to F9.4) as a table: status, who asks, and the dates. No database. */
class CancellationRulesTest {

    private static final LocalDate TODAY = LocalDate.parse("2026-12-10");

    @ParameterizedTest
    @EnumSource(value = CampaignStatus.class, names = {
            "DRAFT", "AWAITING_CREATOR_RESPONSE", "COUNTERED", "AWAITING_CREATOR_RECONFIRMATION"
    })
    void theBrandCancelsFreelyBeforeTheCreatorAcceptsAndIsNotCharged(CampaignStatus status) { // FR-F9.1, EX-F9.1.1
        Plan plan = CancellationRules.plan(campaign(status, "2026-12-20", "2026-12-30"), Side.BRAND, TODAY);

        assertThat(plan.kind()).isEqualTo(Kind.CANCEL);
        assertThat(plan.stage()).isEqualTo(CancellationStage.BEFORE_ACCEPTANCE);
        assertThat(plan.outcome()).isEqualTo(CancellationOutcome.NO_CHARGE);
        assertThat(plan.warnCanceller()).isFalse();
        assertThat(plan.refundReason()).isNull();
        assertThat(plan.closePaymentWindow()).isFalse();
    }

    @ParameterizedTest
    @EnumSource(value = CampaignStatus.class, names = {
            "AWAITING_CREATOR_RESPONSE", "COUNTERED", "AWAITING_CREATOR_RECONFIRMATION"
    })
    void theCreatorCannotCancelARequestSheHasNotAcceptedYet(CampaignStatus status) {
        Plan plan = CancellationRules.plan(campaign(status, "2026-12-20", "2026-12-30"), Side.CREATOR, TODAY);

        assertThat(plan.kind()).isEqualTo(Kind.BLOCKED);
        assertThat(plan.message()).contains("rejecting");
    }

    @ParameterizedTest
    @EnumSource(Side.class)
    void eitherSideCancelsWhileTheBrandHasNotPaidWithAWarningAndNoCharge(Side side) { // FR-F9.2
        Plan plan = CancellationRules.plan(campaign(CampaignStatus.AWAITING_PAYMENT, "2026-12-20", "2026-12-30"), side,
                TODAY);

        assertThat(plan.kind()).isEqualTo(Kind.CANCEL);
        assertThat(plan.stage()).isEqualTo(CancellationStage.BEFORE_WORK);
        assertThat(plan.outcome()).isEqualTo(CancellationOutcome.NO_CHARGE);
        assertThat(plan.warnCanceller()).isTrue();
        assertThat(plan.closePaymentWindow()).isTrue();
        assertThat(plan.refundReason()).isNull();
    }

    @ParameterizedTest
    @EnumSource(Side.class)
    void eitherSideCancelsAPaidCampaignBeforeWorkStartsAndTheBrandIsFullyRefunded(Side side) { // FR-F9.2, EX-F9.1.2
        Plan plan = CancellationRules.plan(campaign(CampaignStatus.ACTIVE, "2026-12-11", "2026-12-30"), side, TODAY);

        assertThat(plan.kind()).isEqualTo(Kind.CANCEL);
        assertThat(plan.stage()).isEqualTo(CancellationStage.BEFORE_WORK);
        assertThat(plan.outcome()).isEqualTo(CancellationOutcome.FULL_REFUND);
        assertThat(plan.warnCanceller()).isTrue();
        assertThat(plan.refundReason()).isEqualTo("CANCELLED_BEFORE_WORK");
    }

    @ParameterizedTest
    @EnumSource(Side.class)
    void onTheStartDateItselfWorkHasNotStartedYet(Side side) { // "start date has passed" means after it
        Plan plan = CancellationRules.plan(campaign(CampaignStatus.ACTIVE, "2026-12-10", "2026-12-30"), side, TODAY);

        assertThat(plan.kind()).isEqualTo(Kind.CANCEL);
        assertThat(plan.stage()).isEqualTo(CancellationStage.BEFORE_WORK);
    }

    @ParameterizedTest
    @EnumSource(Side.class)
    void onceTheStartDateHasPassedACancellationGoesToTheDisputeProcess(Side side) { // FR-F9.3, EX-F9.1.3
        Plan plan = CancellationRules.plan(campaign(CampaignStatus.ACTIVE, "2026-12-09", "2026-12-30"), side, TODAY);

        assertThat(plan.kind()).isEqualTo(Kind.NEEDS_DISPUTE);
        assertThat(plan.stage()).isEqualTo(CancellationStage.WORK_STARTED);
        assertThat(plan.workStartedBecause()).isEqualTo("START_DATE_PASSED");
        assertThat(plan.refundReason()).isNull();
    }

    @ParameterizedTest
    @EnumSource(Side.class)
    void aSubmittedProofMeansWorkStartedEvenBeforeTheStartDate(Side side) {
        Campaign campaign = campaign(CampaignStatus.ACTIVE, "2026-12-20", "2026-12-30");
        ReflectionTestUtils.setField(campaign, "currentSubmissionId", 5L);

        Plan plan = CancellationRules.plan(campaign, side, TODAY);

        assertThat(plan.kind()).isEqualTo(Kind.NEEDS_DISPUTE);
        assertThat(plan.workStartedBecause()).isEqualTo("PROOF_SUBMITTED");
    }

    @ParameterizedTest
    @EnumSource(value = CampaignStatus.class, names = {"PROOF_SUBMITTED", "CORRECTIONS_REQUESTED"})
    void deliveredWorkGoesToTheDisputeProcess(CampaignStatus status) { // EX-F9.1.3 "delivered"
        Campaign campaign = campaign(status, "2026-12-01", "2026-12-30");
        ReflectionTestUtils.setField(campaign, "currentSubmissionId", 5L);

        assertThat(CancellationRules.plan(campaign, Side.BRAND, TODAY).kind()).isEqualTo(Kind.NEEDS_DISPUTE);
        assertThat(CancellationRules.plan(campaign, Side.CREATOR, TODAY).kind()).isEqualTo(Kind.NEEDS_DISPUTE);
    }

    @Test
    void noProofByTheLastPostingDateTheBrandCancelsWithAFullRefundAndNoWarning() { // FR-F9.4, EX-F9.1.4
        Campaign campaign = campaign(CampaignStatus.ACTIVE, "2026-12-01", "2026-12-09");

        Plan plan = CancellationRules.plan(campaign, Side.BRAND, TODAY);

        assertThat(plan.kind()).isEqualTo(Kind.CANCEL);
        assertThat(plan.stage()).isEqualTo(CancellationStage.NO_PROOF_BY_DEADLINE);
        assertThat(plan.outcome()).isEqualTo(CancellationOutcome.FULL_REFUND);
        assertThat(plan.refundReason()).isEqualTo("NO_PROOF_BY_DEADLINE");
        assertThat(plan.warnCanceller()).isFalse();
        assertThat(CancellationRules.noProofByDeadline(campaign, TODAY)).isTrue();
    }

    @Test
    void onTheLastPostingDateItselfTheDeadlineHasNotPassed() {
        Campaign campaign = campaign(CampaignStatus.ACTIVE, "2026-12-01", "2026-12-10");

        assertThat(CancellationRules.noProofByDeadline(campaign, TODAY)).isFalse();
        assertThat(CancellationRules.plan(campaign, Side.BRAND, TODAY).kind()).isEqualTo(Kind.NEEDS_DISPUTE);
    }

    @Test
    void theCreatorCannotUseTheNoProofRouteSheIsInTheDisputeProcess() {
        Campaign campaign = campaign(CampaignStatus.ACTIVE, "2026-12-01", "2026-12-09");

        assertThat(CancellationRules.plan(campaign, Side.CREATOR, TODAY).kind()).isEqualTo(Kind.NEEDS_DISPUTE);
    }

    @Test
    void aReleaseThatWasAuthorizedCannotBeCancelledByAnyone() { // design Q5, T11
        Campaign campaign = campaign(CampaignStatus.PROOF_SUBMITTED, "2026-12-01", "2026-12-30");
        campaign.authorizeRelease(Campaign.ReleaseSource.APPROVAL, 5L, 6L, Instant.parse("2026-12-09T10:00:00Z"));

        for (Side side : Side.values()) {
            Plan plan = CancellationRules.plan(campaign, side, TODAY);
            assertThat(plan.kind()).isEqualTo(Kind.BLOCKED);
            assertThat(plan.message()).contains("authorized for release");
        }
    }

    @ParameterizedTest
    @EnumSource(value = CampaignStatus.class,
            names = {"REJECTED", "DECLINED", "EXPIRED", "DISPUTED", "COMPLETED", "CANCELLED", "REMOVED"})
    void nothingCancelsACampaignThatAlreadyEnded(CampaignStatus status) {
        for (Side side : Side.values()) {
            assertThat(CancellationRules.plan(campaign(status, "2026-12-01", "2026-12-30"), side, TODAY).kind())
                    .as("%s by %s", status, side).isEqualTo(Kind.BLOCKED);
        }
    }

    private static Campaign campaign(CampaignStatus status, String start, String lastPosting) {
        Campaign campaign = new Campaign(1L, "Test", Instant.parse("2026-11-01T00:00:00Z"));
        ReflectionTestUtils.setField(campaign, "status", status);
        ReflectionTestUtils.setField(campaign, "startDate", LocalDate.parse(start));
        ReflectionTestUtils.setField(campaign, "lastPostingDate", LocalDate.parse(lastPosting));
        return campaign;
    }
}
