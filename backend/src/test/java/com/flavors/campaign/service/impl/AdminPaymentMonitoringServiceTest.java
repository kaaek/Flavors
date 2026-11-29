package com.flavors.campaign.service.impl;

import com.flavors.campaign.api.CampaignStatus;
import com.flavors.campaign.entity.Campaign;
import com.flavors.campaign.repository.CampaignRepository;
import com.flavors.campaign.service.AdminPaymentMonitoringService;
import com.flavors.payment.api.EscrowStatus;
import com.flavors.payment.api.PaymentMonitoring;
import com.flavors.payment.api.PaymentMonitoring.PaymentDetails;
import com.flavors.payment.api.PaymentMonitoring.TransactionView;
import com.flavors.repository.BrandRepository;
import com.flavors.repository.CreatorProfileRepository;
import com.flavors.entity.Brand;
import com.flavors.entity.CreatorProfile;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class AdminPaymentMonitoringServiceTest {

    private final CampaignRepository campaigns =
            mock(CampaignRepository.class);

    private final PaymentMonitoring payments =
            mock(PaymentMonitoring.class);

    private final BrandRepository brands =
            mock(BrandRepository.class);

    private final CreatorProfileRepository creators =
            mock(CreatorProfileRepository.class);

    private final AdminPaymentMonitoringService service =
            new AdminPaymentMonitoringService(
                    campaigns, payments, brands, creators);

    private Campaign campaign;

    @BeforeEach
    void setUp() {

        campaign = new Campaign(
                1L, "Summer campaign", Instant.now());

        ReflectionTestUtils.setField(campaign, "id", 10L);
        ReflectionTestUtils.setField(campaign, "creatorId", 2L);
        ReflectionTestUtils.setField(
                campaign, "agreedPriceCents", 20000L);
        ReflectionTestUtils.setField(
                campaign, "status", CampaignStatus.ACTIVE);

        when(campaigns.findAll())
                .thenReturn(List.of(campaign));

        when(campaigns.findById(10L))
                .thenReturn(Optional.of(campaign));

        Brand brand = mock(Brand.class);

        when(brand.getBusinessName())
                .thenReturn("Test Brand");

        when(brands.findById(1L))
                .thenReturn(Optional.of(brand));

        CreatorProfile creator = mock(CreatorProfile.class);

        when(creator.getDisplayName())
                .thenReturn("Test Creator");

        when(creators.findById(2L))
                .thenReturn(Optional.of(creator));
    }

    // TC-F23.1.1
    @Test
    void heldPaymentShowsCampaignBrandAndCreator() {

        when(payments.details(10L))
                .thenReturn(Optional.of(new PaymentDetails(
                        EscrowStatus.HELD,
                        20000L,
                        List.of())));

        var detail = service.get(10L);

        assertThat(detail.payment().campaignName())
                .isEqualTo("Summer campaign");

        assertThat(detail.payment().brandName())
                .isEqualTo("Test Brand");

        assertThat(detail.payment().creatorName())
                .isEqualTo("Test Creator");

        assertThat(detail.payment().displayStatus())
                .isEqualTo("Held");
    }

    // TC-F23.1.2
    @Test
    void failedPaymentShowsAwaitingPaymentWithoutDuplicates() {

        ReflectionTestUtils.setField(
                campaign,
                "status",
                CampaignStatus.AWAITING_PAYMENT);

        when(payments.statuses())
                .thenReturn(Map.of(10L, EscrowStatus.PENDING));

        when(payments.details(10L))
                .thenReturn(Optional.of(new PaymentDetails(
                        EscrowStatus.PENDING,
                        20000L,
                        List.of(
                                new TransactionView(
                                        2L, "CHARGE", "FAILED",
                                        20000L, Instant.now()),
                                new TransactionView(
                                        1L, "CHARGE", "FAILED",
                                        20000L, Instant.now())
                        ))));

        var rows = service.list();

        assertThat(rows).hasSize(1);

        assertThat(rows.getFirst().displayStatus())
                .isEqualTo("Awaiting payment");

        assertThat(service.get(10L).history())
                .hasSize(2)
                .allMatch(transaction ->
                        transaction.status().equals("FAILED"));
    }

    // TC-F23.1.3
    @Test
    void disputedPaymentShowsFrozenStatus() {

        ReflectionTestUtils.setField(
                campaign,
                "status",
                CampaignStatus.DISPUTED);

        when(payments.statuses())
                .thenReturn(Map.of(10L, EscrowStatus.FROZEN));

        when(payments.details(10L))
                .thenReturn(Optional.of(new PaymentDetails(
                        EscrowStatus.FROZEN,
                        20000L,
                        List.of())));

        assertThat(service.list().getFirst().displayStatus())
                .isEqualTo("Frozen");

        assertThat(service.get(10L).payment().displayStatus())
                .isEqualTo("Frozen");
    }

    @Test
    void campaignWithoutPaymentAttemptIsStillListed() {

        ReflectionTestUtils.setField(
                campaign,
                "status",
                CampaignStatus.AWAITING_PAYMENT);

        when(payments.statuses()).thenReturn(Map.of());

        when(payments.details(10L))
                .thenReturn(Optional.empty());

        assertThat(service.list()).hasSize(1);

        assertThat(service.list().getFirst().displayStatus())
                .isEqualTo("Awaiting payment");

        assertThat(service.get(10L).history()).isEmpty();
    }
}