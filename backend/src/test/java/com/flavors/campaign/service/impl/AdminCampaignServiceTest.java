package com.flavors.campaign.service;

import com.flavors.campaign.api.CampaignStatus;
import com.flavors.campaign.entity.Campaign;
import com.flavors.campaign.messaging.CampaignOutbox;
import com.flavors.campaign.repository.CampaignRepository;
import com.flavors.service.AuditLogger;

import java.time.Instant;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.server.ResponseStatusException;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class AdminCampaignServiceTest {

    private final CampaignRepository campaigns =
            mock(CampaignRepository.class);

    private final CampaignOutbox outbox =
            mock(CampaignOutbox.class);

    private final AuditLogger audit =
            mock(AuditLogger.class);

    private final AdminCampaignService service =
            new AdminCampaignService(campaigns, outbox, audit);

    private Campaign campaign;

    @BeforeEach
    void setUp() {
        campaign = new Campaign(
                1L, "Test campaign", Instant.now());

        ReflectionTestUtils.setField(campaign, "id", 10L);
        ReflectionTestUtils.setField(
                campaign, "status", CampaignStatus.ACTIVE);
        ReflectionTestUtils.setField(
                campaign, "agreedPriceCents", 20000L);

        when(campaigns.findByIdForUpdate(10L))
                .thenReturn(Optional.of(campaign));
    }

    // TC-F22.1.1
    @Test
    void activeCampaignIsRemovedAndRecorded() {

        service.remove(10L, 99L, "Inappropriate content");

        assertThat(campaign.getStatus())
                .isEqualTo(CampaignStatus.REMOVED);

        assertThat(campaign.getRemovedReason())
                .isEqualTo("Inappropriate content");

        verify(outbox).refundRemovedCampaign(campaign);

        verify(audit).record(
                eq("CAMPAIGN_REMOVED"),
                eq("campaign"),
                eq(10L),
                argThat(details ->
                        details.get("adminId").equals(99L)
                        && details.get("reason")
                                .equals("Inappropriate content")
                        && details.containsKey("removedAt")));
    }

    // TC-F22.1.2
    @Test
    void campaignCannotBeRemovedWithoutReason() {

        assertThatThrownBy(() ->
                service.remove(10L, 99L, "   "))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(error ->
                        assertThat(
                                ((ResponseStatusException) error)
                                        .getStatusCode())
                                .isEqualTo(HttpStatus.BAD_REQUEST));

        assertThat(campaign.getStatus())
                .isEqualTo(CampaignStatus.ACTIVE);

        verifyNoInteractions(outbox, audit);
    }

    // TC-F22.1.3
    @Test
    void campaignCannotBeRemovedTwice() {

        service.remove(10L, 99L, "First reason");

        assertThatThrownBy(() ->
                service.remove(10L, 99L, "Second reason"))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(error ->
                        assertThat(
                                ((ResponseStatusException) error)
                                        .getStatusCode())
                                .isEqualTo(HttpStatus.CONFLICT));

        assertThat(campaign.getRemovedReason())
                .isEqualTo("First reason");

        verify(outbox, times(1))
                .refundRemovedCampaign(campaign);

        verify(audit, times(1)).record(
                eq("CAMPAIGN_REMOVED"),
                eq("campaign"),
                eq(10L),
                anyMap());
    }
}