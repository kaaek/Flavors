package com.flavors.campaign.entity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.flavors.campaign.api.CampaignStatus;
import com.flavors.campaign.enums.DisputeOrigin;
import com.flavors.campaign.enums.DisputeStatus;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.beans.BeanUtils;
import org.springframework.test.util.ReflectionTestUtils;

/** The dispute's own rules (FR-F8.3, FR-F8.5, FR-F8.6) and the campaign transitions that go with it. */
class DisputeTest {

    private static final Instant OPENED = Instant.parse("2026-11-26T10:00:00Z");

    @Test
    void evidenceIsWelcomeForThreeDaysAndTheAdminHasSevenAsATargetNotATimer() {
        Dispute dispute = new Dispute(42, DisputeOrigin.REJECTION, 9L, 5L, OPENED);

        assertThat(dispute.getEvidenceDeadline()).isEqualTo(OPENED.plus(Duration.ofDays(3)));
        assertThat(dispute.decisionDeadline()).isEqualTo(OPENED.plus(Duration.ofDays(7)));
        assertThat(dispute.acceptsEvidence(OPENED.plus(Duration.ofDays(3)).minusSeconds(1))).isTrue();
        assertThat(dispute.acceptsEvidence(OPENED.plus(Duration.ofDays(3)))).isFalse();
        // Past the admin's seven days it is still open, still decidable: no timer acts.
        assertThat(dispute.isOpen()).isTrue();
        dispute.decide(40, 1L, OPENED.plus(Duration.ofDays(30)));
        assertThat(dispute.getStatus()).isEqualTo(DisputeStatus.DECIDED);
    }

    @Test
    void aDecisionIsFinalAndNeedsAShareFromZeroToOneHundred() {
        Dispute dispute = new Dispute(42, DisputeOrigin.CANCELLATION, 7L, null, OPENED);
        assertThatThrownBy(() -> dispute.decide(101, 1L, OPENED)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> dispute.decide(-1, 1L, OPENED)).isInstanceOf(IllegalArgumentException.class);

        dispute.decide(0, 1L, OPENED);

        assertThat(dispute.getCreatorSharePercent()).isZero();
        assertThat(dispute.acceptsEvidence(OPENED)).as("no evidence after a decision").isFalse();
        assertThatThrownBy(() -> dispute.decide(100, 2L, OPENED)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new Dispute(42, DisputeOrigin.REJECTION, 9L, 5L, OPENED).markSettled(OPENED))
                .as("only a decided dispute settles").isInstanceOf(IllegalStateException.class);
    }

    @Test
    void settlingTwiceKeepsTheFirstTime() {
        Dispute dispute = new Dispute(42, DisputeOrigin.REJECTION, 9L, 5L, OPENED);
        dispute.decide(60, 1L, OPENED);
        dispute.markSettled(OPENED.plusSeconds(60));
        dispute.markSettled(OPENED.plusSeconds(120));

        assertThat(dispute.getSettledAt()).isEqualTo(OPENED.plusSeconds(60));
    }

    @Test
    void aCampaignOpensItsDisputeOnlyBeforeTheReleaseIsAuthorizedAndEndsCompleted() {
        for (CampaignStatus from : new CampaignStatus[] {CampaignStatus.ACTIVE, CampaignStatus.PROOF_SUBMITTED,
                CampaignStatus.CORRECTIONS_REQUESTED}) {
            Campaign campaign = campaign(from);
            campaign.openDispute(OPENED);
            assertThat(campaign.getStatus()).isEqualTo(CampaignStatus.DISPUTED);
            assertThat(campaign.getStateVersion()).isEqualTo(1);
            campaign.decideDispute(OPENED);
            assertThat(campaign.getStatus()).as("a decision changes the money intent, not the status")
                    .isEqualTo(CampaignStatus.DISPUTED);
            assertThat(campaign.getStateVersion()).isEqualTo(2);
            campaign.completeAfterDispute(Campaign.MoneyOutcome.SPLIT, OPENED);
            assertThat(campaign.getStatus()).isEqualTo(CampaignStatus.COMPLETED);
            assertThat(campaign.getMoneyOutcome()).isEqualTo(Campaign.MoneyOutcome.SPLIT);
            assertThatThrownBy(() -> campaign.completeAfterDispute(Campaign.MoneyOutcome.RELEASED, OPENED))
                    .isInstanceOf(IllegalStateException.class);
        }
        Campaign authorized = campaign(CampaignStatus.PROOF_SUBMITTED);
        authorized.authorizeRelease(Campaign.ReleaseSource.TIMER_C, 5L, null, OPENED);
        assertThatThrownBy(() -> authorized.openDispute(OPENED)).as("the release is irrevocable")
                .isInstanceOf(IllegalStateException.class);
        for (CampaignStatus from : new CampaignStatus[] {CampaignStatus.AWAITING_PAYMENT, CampaignStatus.COMPLETED,
                CampaignStatus.CANCELLED, CampaignStatus.REMOVED, CampaignStatus.DISPUTED}) {
            assertThatThrownBy(() -> campaign(from).openDispute(OPENED)).isInstanceOf(IllegalStateException.class);
        }
        assertThatThrownBy(() -> campaign(CampaignStatus.ACTIVE).decideDispute(OPENED))
                .isInstanceOf(IllegalStateException.class);
    }

    private static Campaign campaign(CampaignStatus status) {
        Campaign campaign = BeanUtils.instantiateClass(Campaign.class);
        ReflectionTestUtils.setField(campaign, "status", status);
        return campaign;
    }
}
