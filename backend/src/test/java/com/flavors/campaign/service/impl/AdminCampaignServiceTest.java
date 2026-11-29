package com.flavors.campaign.service;

import com.flavors.campaign.api.CampaignStatus;
import com.flavors.campaign.entity.Campaign;
import com.flavors.campaign.messaging.CampaignOutbox;
import com.flavors.campaign.repository.CampaignRepository;
import com.flavors.service.AuditLogger;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;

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
            new AdminCampaignService(campaigns, outbox, audit,
                    Clock.fixed(Instant.parse("2026-06-01T09:00:00.123456789Z"), ZoneOffset.UTC));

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
        verify(outbox).statusChanged(campaign, CampaignStatus.ACTIVE, Instant.parse("2026-06-01T09:00:00.123456Z"));

        verify(audit).record(
                eq("CAMPAIGN_REMOVED"),
                eq("campaign"),
                eq(10L),
                argThat(details ->
                        details.get("adminId").equals(99L)
                        && details.get("reason")
                                .equals("Inappropriate content")
                        && details.get("removedAt").equals("2026-06-01T09:00:00.123456Z")
                        && details.get("previousStatus").equals("ACTIVE")));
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
    @Test
    void removalWhileAwaitingPaymentClosesPaymentWindow() {
        ReflectionTestUtils.setField(
                campaign, "status",
                CampaignStatus.AWAITING_PAYMENT);

        service.remove(10L, 99L, "Rules violation");

        assertThat(campaign.getStatus())
                .isEqualTo(CampaignStatus.REMOVED);

        verify(outbox).closePaymentWindow(campaign, "REMOVED");
        verify(outbox, never()).refundRemovedCampaign(any());
    }

    @Test
    void removalAfterReleaseAuthorizationIsRefused() {
        ReflectionTestUtils.setField(
                campaign, "status",
                CampaignStatus.PROOF_SUBMITTED);

        ReflectionTestUtils.setField(
                campaign, "releaseAuthorizedAt", Instant.now());

        assertThatThrownBy(() ->
                service.remove(10L, 99L, "Rules violation"))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(error ->
                        assertThat(((ResponseStatusException) error)
                                .getStatusCode())
                                .isEqualTo(HttpStatus.CONFLICT));

        assertThat(campaign.getStatus())
                .isEqualTo(CampaignStatus.PROOF_SUBMITTED);

        verifyNoInteractions(outbox, audit);
    }

    @Test
    void disputedCampaignCannotBeRemoved() {
        ReflectionTestUtils.setField(
                campaign, "status", CampaignStatus.DISPUTED);

        assertThatThrownBy(() ->
                service.remove(10L, 99L, "Rules violation"))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(error ->
                        assertThat(((ResponseStatusException) error)
                                .getStatusCode())
                                .isEqualTo(HttpStatus.CONFLICT));

        assertThat(campaign.getStatus())
                .isEqualTo(CampaignStatus.DISPUTED);

        verifyNoInteractions(outbox, audit);
    }

    @Test
    void cancelledCampaignCannotBeRemoved() {
        ReflectionTestUtils.setField(
                campaign, "status", CampaignStatus.CANCELLED);

        assertThatThrownBy(() ->
                service.remove(10L, 99L, "Rules violation"))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(error ->
                        assertThat(((ResponseStatusException) error)
                                .getStatusCode())
                                .isEqualTo(HttpStatus.CONFLICT));

        assertThat(campaign.getStatus())
                .isEqualTo(CampaignStatus.CANCELLED);

        verifyNoInteractions(outbox, audit);
    }
    @Test
    void campaignListUsesPagination() {

        var request = PageRequest.of(
                0,
                20,
                Sort.by(Sort.Direction.DESC, "id"));

        when(campaigns.findAll(request))
                .thenReturn(new PageImpl<>(
                        List.of(campaign), request, 21));

        var result = service.list(0, 20);

        assertThat(result.getTotalPages()).isEqualTo(2);

        assertThat(result.getContent()).hasSize(1);

        assertThat(result.getContent().getFirst().id())
                .isEqualTo(10L);

        verify(campaigns).findAll(request);
        verify(campaigns, never()).findAll();
    }

    @Test
    void invalidPageSizeIsRejected() {

        assertThatThrownBy(() -> service.list(0, 101))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(error ->
                        assertThat(((ResponseStatusException) error)
                                .getStatusCode())
                                .isEqualTo(HttpStatus.BAD_REQUEST));

        verifyNoInteractions(outbox, audit);
    }
}
