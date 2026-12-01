package com.flavors.campaign.service;

import static com.flavors.campaign.service.AdminPaymentMonitoringService.Status.AWAITING_PAYMENT;
import static com.flavors.campaign.service.AdminPaymentMonitoringService.Status.CHARGE_FAILED;
import static com.flavors.campaign.service.AdminPaymentMonitoringService.Status.FROZEN;
import static com.flavors.campaign.service.AdminPaymentMonitoringService.Status.HELD;
import static com.flavors.campaign.service.AdminPaymentMonitoringService.Status.NEEDS_REVIEW;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.flavors.campaign.api.CampaignStatus;
import com.flavors.campaign.repository.CampaignRepository;
import com.flavors.campaign.repository.CampaignRepository.PaymentFacts;
import com.flavors.entity.Brand;
import com.flavors.entity.CreatorProfile;
import com.flavors.payment.api.EscrowStatus;
import com.flavors.payment.api.PaymentMonitoring;
import com.flavors.payment.api.PaymentMonitoring.PaymentSnapshot;
import com.flavors.payment.api.PaymentMonitoring.RefundOperations;
import com.flavors.payment.api.PaymentMonitoring.TransactionView;
import com.flavors.repository.BrandRepository;
import com.flavors.repository.CreatorProfileRepository;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.web.server.ResponseStatusException;

class AdminPaymentMonitoringServiceTest {
    private final CampaignRepository campaigns = mock(CampaignRepository.class);
    private final PaymentMonitoring payments = mock(PaymentMonitoring.class);
    private final BrandRepository brands = mock(BrandRepository.class);
    private final CreatorProfileRepository creators = mock(CreatorProfileRepository.class);
    private final AdminPaymentMonitoringService service =
            new AdminPaymentMonitoringService(campaigns, payments, brands, creators);
    private final PaymentFacts campaign = mock(PaymentFacts.class);

    @BeforeEach
    void setUp() {
        when(campaign.getId()).thenReturn(10L);
        when(campaign.getName()).thenReturn("Summer campaign");
        when(campaign.getBrandId()).thenReturn(1L);
        when(campaign.getCreatorId()).thenReturn(2L);
        when(campaign.getAgreedPriceCents()).thenReturn(20_000L);
        when(campaigns.findPaymentMonitoringFacts(List.of(10L))).thenReturn(List.of(campaign));
        var brand = mock(Brand.class);
        when(brand.getUserId()).thenReturn(1L);
        when(brand.getBusinessName()).thenReturn("Test Brand");
        when(brands.findAllById(List.of(1L))).thenReturn(List.of(brand));
        var creator = mock(CreatorProfile.class);
        when(creator.getUserId()).thenReturn(2L);
        when(creator.getDisplayName()).thenReturn("Test Creator");
        when(creators.findAllById(List.of(2L))).thenReturn(List.of(creator));
        when(payments.history(42L, PageRequest.ofSize(20))).thenReturn(new PageImpl<>(List.of()));
    }

    // TC-F23.1.1
    @Test
    void heldPaymentShowsCampaignParticipantsAndActualEscrowAmount() {
        when(campaign.getStatus()).thenReturn(CampaignStatus.ACTIVE);
        when(payments.snapshots(List.of(10L))).thenReturn(Map.of(10L, escrow(EscrowStatus.HELD, "SUCCEEDED")));

        var row = service.get(10L, 0, 20).payment();

        assertThat(row.campaignName()).isEqualTo("Summer campaign");
        assertThat(row.brandName()).isEqualTo("Test Brand");
        assertThat(row.creatorName()).isEqualTo("Test Creator");
        assertThat(row.paymentStatus()).isEqualTo(HELD);
        assertThat(row.escrow().amountCents()).isEqualTo(21_500);
        assertThat(row.expectedAmountCents()).isEqualTo(20_000);
        verify(brands).findAllById(List.of(1L));
        verify(creators).findAllById(List.of(2L));
    }

    // TC-F23.1.2
    @Test
    void failedAttemptsKeepOneCampaignRowAndAppearInHistory() {
        when(campaign.getStatus()).thenReturn(CampaignStatus.AWAITING_PAYMENT);
        when(campaigns.findAwaitingPaymentIds(null, PageRequest.ofSize(100))).thenReturn(List.of(10L));
        when(payments.campaignIdsBefore(null, 100)).thenReturn(List.of(10L));
        when(payments.escrowCount()).thenReturn(1L);
        when(payments.escrowCountForCampaigns(List.of(10L))).thenReturn(1L);
        when(payments.snapshots(List.of(10L))).thenReturn(Map.of(10L, escrow(EscrowStatus.PENDING, "FAILED")));
        var failed = List.of(new TransactionView(2L, "CHARGE", "FAILED", 21_500L, Instant.EPOCH),
                new TransactionView(1L, "CHARGE", "FAILED", 21_500L, Instant.EPOCH));
        when(payments.history(42L, PageRequest.ofSize(20))).thenReturn(new PageImpl<>(failed));

        var page = service.list(0, 20, null);

        assertThat(page.content()).singleElement().satisfies(row -> assertThat(row.paymentStatus()).isEqualTo(CHARGE_FAILED));
        assertThat(page.content().getFirst().awaitingPayment()).isTrue();
        assertThat(page.totalElements()).isEqualTo(1);
        assertThat(service.get(10L, 0, 20).history().content()).containsExactlyElementsOf(failed);
    }

    // TC-F23.1.3 (the real dispute flow is also covered in DisputeSettlementIT)
    @Test
    void disputedPaymentShowsFrozenStatus() {
        when(campaign.getStatus()).thenReturn(CampaignStatus.DISPUTED);
        when(payments.campaignIdsBefore(null, 100)).thenReturn(List.of(10L));
        when(payments.snapshots(List.of(10L))).thenReturn(Map.of(10L, escrow(EscrowStatus.FROZEN, "SUCCEEDED")));

        assertThat(service.list(0, 20, FROZEN).content()).hasSize(1);
        assertThat(service.get(10L, 0, 20).payment().paymentStatus()).isEqualTo(FROZEN);
    }

    // EEC-108: a stuck refund is flagged in the existing view, under the same filter as a payout that needs review.
    @Test
    void stuckRefundNeedsReviewAndHealthyRetryDoesNot() {
        when(campaign.getStatus()).thenReturn(CampaignStatus.CANCELLED);
        when(payments.campaignIdsBefore(null, 100)).thenReturn(List.of(10L));
        var retrying = new RefundOperations(1, 0, 21_500, 0, true, false, 3, "PROVIDER_REFUND_FAILED", Instant.EPOCH);
        when(payments.snapshots(List.of(10L))).thenReturn(Map.of(10L, escrow(EscrowStatus.HELD, "SUCCEEDED", retrying)));
        assertThat(service.list(0, 20, NEEDS_REVIEW).content()).isEmpty();

        var stuck = new RefundOperations(1, 0, 21_500, 0, true, true, 10, "PROVIDER_REFUND_FAILED", Instant.EPOCH);
        when(payments.snapshots(List.of(10L))).thenReturn(Map.of(10L, escrow(EscrowStatus.HELD, "SUCCEEDED", stuck)));
        assertThat(service.list(0, 20, NEEDS_REVIEW).content()).singleElement()
                .satisfies(row -> assertThat(row.escrow().refunds().needsAttention()).isTrue());
    }

    @Test
    void campaignAwaitingPaymentWithoutEscrowHasExpectedAmountAndEmptyHistory() {
        when(campaign.getStatus()).thenReturn(CampaignStatus.AWAITING_PAYMENT);
        when(campaigns.findAwaitingPaymentIds(null, PageRequest.ofSize(100))).thenReturn(List.of(10L));

        assertThat(service.list(0, 20, AWAITING_PAYMENT).content()).hasSize(1);
        var detail = service.get(10L, 0, 20);
        assertThat(detail.payment().escrow()).isNull();
        assertThat(detail.payment().expectedAmountCents()).isEqualTo(20_000);
        assertThat(detail.history().content()).isEmpty();
    }

    @ParameterizedTest
    @EnumSource(value = CampaignStatus.class, names = "AWAITING_PAYMENT", mode = EnumSource.Mode.EXCLUDE)
    void otherCampaignsWithoutEscrowDoNotQualify(CampaignStatus status) {
        when(campaign.getStatus()).thenReturn(status);

        assertThat(service.list(0, 20, null).content()).isEmpty();
        assertThatThrownBy(() -> service.get(10L, 0, 20)).isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("404");
        verifyNoInteractions(brands, creators);
    }

    private static PaymentSnapshot escrow(EscrowStatus status, String latest) {
        return escrow(status, latest, new RefundOperations(0, 0, 0, 0, false, false, null, null, null));
    }

    private static PaymentSnapshot escrow(EscrowStatus status, String latest, RefundOperations refunds) {
        return new PaymentSnapshot(42, status, 21_500, latest, latest.equals("SUCCEEDED"), null, false, false,
                null, 0, refunds, 0, null);
    }
}
