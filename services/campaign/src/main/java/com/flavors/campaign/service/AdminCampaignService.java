package com.flavors.campaign.service;

import com.flavors.campaign.api.CampaignStatus;
import com.flavors.campaign.entity.Campaign;
import com.flavors.campaign.messaging.CampaignOutbox;
import com.flavors.campaign.repository.CampaignRepository;
import com.flavors.service.AuditLogger;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;

@Service
public class AdminCampaignService {

    private final CampaignRepository campaigns;
    private final CampaignOutbox outbox;
    private final AuditLogger audit;
    private final Clock clock;

    @Autowired
    public AdminCampaignService(CampaignRepository campaigns, CampaignOutbox outbox, AuditLogger audit) {
        this(campaigns, outbox, audit, Clock.systemUTC());
    }

    AdminCampaignService(
            CampaignRepository campaigns,
            CampaignOutbox outbox,
            AuditLogger audit,
            Clock clock) {
        this.campaigns = campaigns;
        this.outbox = outbox;
        this.audit = audit;
        this.clock = clock;
    }

    public record CampaignView(
            Long id,
            String name,
            Long brandId,
            Long creatorId,
            CampaignStatus status,
            String contentRequirements,
            boolean removable
    ) {}

    @Transactional(readOnly = true)
    public Page<CampaignView> list(int page, int size) {

        if (page < 0 || size < 1 || size > 100) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "Invalid pagination parameters.");
        }

        return campaigns.findAll(
                PageRequest.of(
                        page,
                        size,
                        Sort.by(Sort.Direction.DESC, "id")))
                .map(this::view);
    }

    @Transactional(readOnly = true)
    public CampaignView get(long campaignId) {
        return view(campaigns.findById(campaignId)
                .orElseThrow(() -> new ResponseStatusException(
                        HttpStatus.NOT_FOUND,
                        "Campaign not found."
                )));
    }

    @Transactional
    public CampaignView remove(
            long campaignId,
            long adminId,
            String reason) {

        if (reason == null || reason.isBlank()) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "A removal reason is required."
            );
        }

        Campaign campaign = campaigns.findByIdForUpdate(campaignId)
                .orElseThrow(() -> new ResponseStatusException(
                        HttpStatus.NOT_FOUND,
                        "Campaign not found."
                ));

        CampaignStatus previousStatus = campaign.getStatus();
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);

        try {
            campaign.remove(reason, now);
        } catch (IllegalStateException e) {
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT,
                    e.getMessage()
            );
        }

        audit.record(
                "CAMPAIGN_REMOVED",
                "campaign",
                campaignId,
                Map.of(
                        "adminId", adminId,
                        "reason", reason.trim(),
                        "removedAt", now.toString(),
                        "previousStatus", previousStatus.name()
                )
        );

        outbox.statusChanged(campaign, previousStatus, now);

        switch (previousStatus) {
            case AWAITING_PAYMENT ->
                    outbox.closePaymentWindow(campaign, "REMOVED");

            case ACTIVE, PROOF_SUBMITTED, CORRECTIONS_REQUESTED ->
                    outbox.refundRemovedCampaign(campaign);

            default -> {
                // Re-confirmation has no payment window, and completed campaigns need no money operation.
            }
        }

        return view(campaign);
    }

    private CampaignView view(Campaign campaign) {
        boolean removable = switch (campaign.getStatus()) {
            case COMPLETED -> true;
            case AWAITING_CREATOR_RECONFIRMATION, AWAITING_PAYMENT, ACTIVE,
                 PROOF_SUBMITTED, CORRECTIONS_REQUESTED ->
                    !campaign.isReleaseAuthorized();
            default -> false;
        };

        return new CampaignView(
                campaign.getId(),
                campaign.getName(),
                campaign.getBrandId(),
                campaign.getCreatorId(),
                campaign.getStatus(),
                campaign.getContentRequirements(),
                removable
        );
    }
}
