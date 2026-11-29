package com.flavors.campaign.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.flavors.campaign.api.ActivationResult;
import com.flavors.campaign.api.CampaignPaymentState;
import com.flavors.campaign.api.CampaignStatus;
import com.flavors.campaign.api.ProofCampaign;
import com.flavors.campaign.api.ReleaseAuthorizationState;
import com.flavors.campaign.messaging.CampaignOutbox;
import com.flavors.service.AuditLogger;
import com.flavors.campaign.entity.Campaign;
import com.flavors.campaign.repository.CampaignRepository;
import com.flavors.exception.CampaignNotFoundException;
import com.flavors.exception.DeliveryProofNotFoundException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** The campaign facade answers exactly what the payment and proof services used to read from the repository themselves. */
class CampaignFacadeImplTest {

    private static final Instant NOW = Instant.parse("2026-11-29T10:00:00Z");
    private final CampaignRepository campaigns = mock(CampaignRepository.class);
    private final CampaignOutbox outbox = mock(CampaignOutbox.class);
    private final AuditLogger audit = mock(AuditLogger.class);
    private final CampaignFacadeImpl facade = new CampaignFacadeImpl(campaigns, outbox, audit,
            Clock.fixed(NOW, ZoneOffset.UTC));

    private Campaign campaign(CampaignStatus status, Long brandId, Long creatorId, Instant paymentDeadline) {
        Campaign campaign = mock(Campaign.class);
        when(campaign.getId()).thenReturn(42L);
        when(campaign.getName()).thenReturn("Summer");
        when(campaign.getStatus()).thenReturn(status);
        when(campaign.getBrandId()).thenReturn(brandId);
        when(campaign.getCreatorId()).thenReturn(creatorId);
        when(campaign.getAgreedPriceCents()).thenReturn(10_000L);
        when(campaign.getStateVersion()).thenReturn(0L);
        when(campaign.getActivatedChargeTxnId()).thenReturn(null); // Mockito would answer 0 for a Long
        when(campaign.isPaymentWindowOpen(NOW)).thenReturn(paymentDeadline != null && paymentDeadline.isAfter(NOW));
        when(campaign.currentProofRound()).thenReturn(2);
        when(campaign.isScreenshotsRequired()).thenReturn(true);
        when(campaigns.findByIdForUpdate(42L)).thenReturn(Optional.of(campaign));
        when(campaigns.findById(42L)).thenReturn(Optional.of(campaign));
        return campaign;
    }

    @Test
    void aCampaignOfAnotherBrandIsNotFoundWhenAskedWhetherItCanBePaid() {
        campaign(CampaignStatus.AWAITING_PAYMENT, 9L, 7L, NOW.plusSeconds(60));
        when(campaigns.findByIdAndBrandId(42L, 8L)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> facade.payability(8L, 42L, NOW)).isInstanceOf(CampaignNotFoundException.class);
    }

    @Test
    void payabilityIsAPlainReadThatSaysWhetherTheBrandMayPayNow() {
        Campaign open = campaign(CampaignStatus.AWAITING_PAYMENT, 9L, 7L, NOW.plusSeconds(60));
        when(campaigns.findByIdAndBrandId(42L, 9L)).thenReturn(Optional.of(open));
        assertThat(facade.payability(9L, 42L, NOW).payable()).isTrue();
        assertThat(facade.payability(9L, 42L, NOW).agreedPriceCents()).isEqualTo(10_000L);

        Campaign active = campaign(CampaignStatus.ACTIVE, 9L, 7L, NOW.plusSeconds(60));
        when(campaigns.findByIdAndBrandId(42L, 9L)).thenReturn(Optional.of(active));
        assertThat(facade.payability(9L, 42L, NOW).payable()).isFalse();
        assertThat(facade.payability(9L, 42L, NOW).status()).isEqualTo(CampaignStatus.ACTIVE);

        Campaign late = campaign(CampaignStatus.AWAITING_PAYMENT, 9L, 7L, NOW.minusSeconds(1));
        when(campaigns.findByIdAndBrandId(42L, 9L)).thenReturn(Optional.of(late));
        assertThat(facade.payability(9L, 42L, NOW).payable()).isFalse();
        // No campaign lock is ever taken for a payment read (saga S1 step 1).
        verify(campaigns, never()).findByIdForUpdate(any());
    }

    @Test
    void thePaymentStateIsTheCampaignAsAPlainRecord() {
        campaign(CampaignStatus.AWAITING_PAYMENT, 9L, 7L, NOW.plusSeconds(60));

        assertThat(facade.paymentState(42L))
                .isEqualTo(new CampaignPaymentState(42L, "Summer", 9L, 7L, CampaignStatus.AWAITING_PAYMENT));
    }

    @Test
    void aPaidChargeActivatesAnAwaitingCampaignInsideTheWindowAndTellsPayment() {
        Campaign campaign = campaign(CampaignStatus.AWAITING_PAYMENT, 9L, 7L, NOW.plusSeconds(60));

        ActivationResult result = facade.activate(42L, 77L, 10_000L);

        assertThat(result.outcome()).isEqualTo(ActivationResult.Outcome.ACTIVATED);
        verify(campaign).activate(NOW, 77L);
        verify(outbox).activated(campaign, 77L, NOW);
        verify(audit).record("CAMPAIGN_ACTIVATED", "campaign", 42L, java.util.Map.of("chargeTransactionId", 77L));
    }

    @Test
    void theSameChargeAgainIsAlreadyActivatedAndAnotherChargeIsRefused() {
        Campaign campaign = campaign(CampaignStatus.ACTIVE, 9L, 7L, NOW.plusSeconds(60));
        when(campaign.getActivatedChargeTxnId()).thenReturn(77L);

        assertThat(facade.activate(42L, 77L, 10_000L).outcome()).isEqualTo(ActivationResult.Outcome.ALREADY_ACTIVATED);
        ActivationResult other = facade.activate(42L, 78L, 10_000L);

        assertThat(other.outcome()).isEqualTo(ActivationResult.Outcome.REFUSED);
        assertThat(other.reason()).isEqualTo("OTHER_CHARGE_ACTIVATED");
        verify(campaign, never()).activate(any(), anyLong());
        verifyNoInteractions(outbox);
    }

    @Test
    void aCampaignThatIsNotAwaitingPaymentOrWhoseWindowClosedOrWithAnotherPriceRefusesForGood() {
        for (CampaignStatus status : new CampaignStatus[] {CampaignStatus.EXPIRED, CampaignStatus.CANCELLED,
                CampaignStatus.ACTIVE}) {
            Campaign campaign = campaign(status, 9L, 7L, NOW.plusSeconds(60));
            ActivationResult result = facade.activate(42L, 77L, 10_000L);
            assertThat(result.outcome()).isEqualTo(ActivationResult.Outcome.REFUSED);
            assertThat(result.reason()).isEqualTo("NOT_AWAITING_PAYMENT");
            verify(campaign, never()).activate(any(), anyLong());
        }
        campaign(CampaignStatus.AWAITING_PAYMENT, 9L, 7L, NOW.minusSeconds(1));
        assertThat(facade.activate(42L, 77L, 10_000L).reason()).isEqualTo("WINDOW_CLOSED");
        campaign(CampaignStatus.AWAITING_PAYMENT, 9L, 7L, NOW.plusSeconds(60));
        assertThat(facade.activate(42L, 77L, 9_999L).reason()).isEqualTo("AMOUNT_MISMATCH");
        verifyNoInteractions(outbox);
    }

    @Test
    void releaseAuthorizationIsAReadThatFailsClosedUntilCampaignAuthorized() {
        Campaign campaign = campaign(CampaignStatus.PROOF_SUBMITTED, 9L, 7L, null);
        assertThat(facade.releaseAuthorization(42L).authorized()).isFalse();

        when(campaign.isReleaseAuthorized()).thenReturn(true);
        when(campaign.getReleaseSource()).thenReturn(Campaign.ReleaseSource.APPROVAL);
        when(campaign.getReleaseSubmissionId()).thenReturn(5L);
        when(campaign.getReleaseReviewId()).thenReturn(6L);
        ReleaseAuthorizationState state = facade.releaseAuthorization(42L);

        assertThat(state).isEqualTo(new ReleaseAuthorizationState(true, "APPROVAL", 5L, 6L, 7L, 10_000L, 0L));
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
}
