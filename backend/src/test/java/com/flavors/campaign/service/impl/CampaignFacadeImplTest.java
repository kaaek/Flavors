package com.flavors.campaign.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.flavors.campaign.api.CampaignPaymentState;
import com.flavors.campaign.api.CampaignStatus;
import com.flavors.campaign.api.PayableCampaign;
import com.flavors.campaign.api.ProofCampaign;
import com.flavors.campaign.entity.Campaign;
import com.flavors.campaign.repository.CampaignRepository;
import com.flavors.exception.CampaignNotFoundException;
import com.flavors.exception.CampaignResponseStateException;
import com.flavors.exception.DeliveryProofConflictException;
import com.flavors.exception.DeliveryProofNotFoundException;
import java.time.Instant;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** The campaign facade answers exactly what the payment and proof services used to read from the repository themselves. */
class CampaignFacadeImplTest {

    private static final Instant NOW = Instant.parse("2026-11-29T10:00:00Z");
    private final CampaignRepository campaigns = mock(CampaignRepository.class);
    private final CampaignFacadeImpl facade = new CampaignFacadeImpl(campaigns);

    private Campaign campaign(CampaignStatus status, Long brandId, Long creatorId, Instant paymentDeadline) {
        Campaign campaign = mock(Campaign.class);
        when(campaign.getId()).thenReturn(42L);
        when(campaign.getName()).thenReturn("Summer");
        when(campaign.getStatus()).thenReturn(status);
        when(campaign.getBrandId()).thenReturn(brandId);
        when(campaign.getCreatorId()).thenReturn(creatorId);
        when(campaign.getAgreedPriceCents()).thenReturn(10_000L);
        when(campaign.isPaymentWindowOpen(NOW)).thenReturn(paymentDeadline != null && paymentDeadline.isAfter(NOW));
        when(campaign.currentProofRound()).thenReturn(2);
        when(campaign.isScreenshotsRequired()).thenReturn(true);
        when(campaigns.findByIdForUpdate(42L)).thenReturn(Optional.of(campaign));
        when(campaigns.findById(42L)).thenReturn(Optional.of(campaign));
        return campaign;
    }

    @Test
    void aCampaignOfAnotherBrandCannotBePaid() {
        campaign(CampaignStatus.AWAITING_PAYMENT, 9L, 7L, NOW.plusSeconds(60));

        assertThatThrownBy(() -> facade.lockPayableCampaign(8L, 42L, NOW)).isInstanceOf(CampaignNotFoundException.class);
    }

    @Test
    void aCampaignNotWaitingForPaymentCannotBePaid() {
        campaign(CampaignStatus.ACTIVE, 9L, 7L, NOW.plusSeconds(60));

        assertThatThrownBy(() -> facade.lockPayableCampaign(9L, 42L, NOW))
                .isInstanceOf(CampaignResponseStateException.class)
                .hasMessage("This can't be paid: the campaign is ACTIVE, not AWAITING_PAYMENT.");
    }

    @Test
    void aClosedPaymentWindowCannotBePaid() {
        campaign(CampaignStatus.AWAITING_PAYMENT, 9L, 7L, NOW.minusSeconds(1));

        assertThatThrownBy(() -> facade.lockPayableCampaign(9L, 42L, NOW))
                .isInstanceOf(CampaignResponseStateException.class)
                .hasMessage("The time to pay for this campaign has passed.");
        assertThatThrownBy(() -> facade.assertPayableNow(42L, NOW))
                .isInstanceOf(CampaignResponseStateException.class)
                .hasMessage("This can't be paid now: the payment window has closed.");
    }

    @Test
    void aPayableCampaignIsLockedAndAnsweredWithItsAgreedPrice() {
        campaign(CampaignStatus.AWAITING_PAYMENT, 9L, 7L, NOW.plusSeconds(60));

        assertThat(facade.lockPayableCampaign(9L, 42L, NOW)).isEqualTo(new PayableCampaign(42L, 10_000L));
        facade.assertPayableNow(42L, NOW);
        assertThat(facade.lockForPaymentUpdate(42L))
                .isEqualTo(new CampaignPaymentState(42L, "Summer", 9L, 7L, CampaignStatus.AWAITING_PAYMENT));
        assertThat(facade.isPaymentWindowOpen(42L, NOW)).isTrue();
    }

    @Test
    void activatingChangesTheLockedCampaign() {
        Campaign campaign = campaign(CampaignStatus.AWAITING_PAYMENT, 9L, 7L, NOW.plusSeconds(60));

        facade.activate(42L, NOW);

        verify(campaign).activate(NOW);
    }

    @Test
    void aCreatorSeesAReceivedCampaignButNotADraftOrSomeoneElses() {
        campaign(CampaignStatus.AWAITING_PAYMENT, 9L, 7L, null);
        facade.requireReceivedByCreator(7L, 42L);
        assertThatThrownBy(() -> facade.requireReceivedByCreator(8L, 42L)).isInstanceOf(CampaignNotFoundException.class);

        campaign(CampaignStatus.DRAFT, 9L, 7L, null);
        assertThatThrownBy(() -> facade.requireReceivedByCreator(7L, 42L)).isInstanceOf(CampaignNotFoundException.class);
    }

    @Test
    void proofContextIsTheCampaignAsAPlainRecord() {
        campaign(CampaignStatus.ACTIVE, 9L, 7L, null);

        assertThat(facade.proofCampaign(42L))
                .isEqualTo(new ProofCampaign(42L, "Summer", CampaignStatus.ACTIVE, 9L, 7L, 2, null, true));
        when(campaigns.findById(43L)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> facade.proofCampaign(43L)).isInstanceOf(DeliveryProofNotFoundException.class);
    }

    @Test
    void acceptingProofMovesTheLockedCampaignWhenItIsAcceptingThatRound() {
        Campaign campaign = campaign(CampaignStatus.ACTIVE, 9L, 7L, null);

        facade.acceptProofSubmission(42L, 2, NOW, NOW.plusSeconds(3600));

        verify(campaign).markProofSubmitted(NOW, NOW.plusSeconds(3600));
    }

    @Test
    void aRepeatedAcceptanceOfTheSameRoundChangesNothing() {
        Campaign campaign = campaign(CampaignStatus.PROOF_SUBMITTED, 9L, 7L, null);

        ProofCampaign answer = facade.acceptProofSubmission(42L, 2, NOW, NOW.plusSeconds(3600));

        assertThat(answer.status()).isEqualTo(CampaignStatus.PROOF_SUBMITTED);
        verify(campaign, never()).markProofSubmitted(any(), any());
    }

    @Test
    void aCampaignThatMovedOnRefusesTheProofAndStaysAsItWas() {
        for (CampaignStatus status : new CampaignStatus[] {CampaignStatus.CANCELLED, CampaignStatus.EXPIRED,
                CampaignStatus.DISPUTED, CampaignStatus.COMPLETED}) {
            Campaign campaign = campaign(status, 9L, 7L, null);
            assertThatThrownBy(() -> facade.acceptProofSubmission(42L, 2, NOW, NOW.plusSeconds(3600)))
                    .isInstanceOf(DeliveryProofConflictException.class);
            verify(campaign, never()).markProofSubmitted(any(), any());
        }
    }

    @Test
    void anotherRoundIsRefusedEvenWhenTheCampaignIsAcceptingProof() {
        Campaign campaign = campaign(CampaignStatus.ACTIVE, 9L, 7L, null);

        assertThatThrownBy(() -> facade.acceptProofSubmission(42L, 1, NOW, NOW.plusSeconds(3600)))
                .isInstanceOf(DeliveryProofConflictException.class);
        verify(campaign, never()).markProofSubmitted(any(), any());
    }
}
