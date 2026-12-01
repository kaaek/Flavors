package com.flavors.campaign.service.impl;

import com.flavors.campaign.api.CampaignStatus;
import com.flavors.campaign.entity.Campaign;
import com.flavors.campaign.entity.Dispute;
import com.flavors.campaign.enums.DisputeOrigin;
import com.flavors.campaign.messaging.CampaignOutbox;
import com.flavors.campaign.repository.CampaignRepository;
import com.flavors.campaign.repository.DisputeRepository;
import com.flavors.campaign.service.CancellationDisputeGateway;
import com.flavors.entity.Notification;
import com.flavors.notification.api.NotificationWritePort;
import com.flavors.service.AuditLogger;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Opens a dispute (saga S5, EEC-54). Both triggers go through here, always inside a transaction that already holds the
 * campaign's row lock: the brand's rejection ({@code ProofReviewServiceImpl}) and a cancellation after work started (the
 * {@link CancellationDisputeGateway} that EEC-55 left for this story). In one transaction it opens the dispute, moves the
 * campaign to DISPUTED, raises the version and writes {@code FreezeEscrow}, so the dispute, the status and the command
 * exist together or not at all. The payment is frozen from then on (FR-F8.2): nothing but the admin's decision moves it.
 */
@Component
public class DisputeOpener implements CancellationDisputeGateway {

    private final CampaignRepository campaigns;
    private final DisputeRepository disputes;
    private final CampaignOutbox outbox;
    private final AuditLogger audit;
    private final NotificationWritePort notifications;

    @Autowired
    public DisputeOpener(CampaignRepository campaigns, DisputeRepository disputes, CampaignOutbox outbox,
                         AuditLogger audit, NotificationWritePort notifications) {
        this.campaigns = campaigns;
        this.disputes = disputes;
        this.outbox = outbox;
        this.audit = audit;
        this.notifications = notifications;
    }

    /** EX-F8.1.1: a cancellation after work started enters the same dispute process, with the canceller as the opener. */
    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean openDisputeForCancellation(Campaign campaign, long cancelledBy, Instant now) {
        open(campaign, DisputeOrigin.CANCELLATION, cancelledBy, null, now);
        return true;
    }

    /**
     * @param campaign the campaign, locked by the caller
     * @param reviewId the brand's rejecting review; null for a cancellation
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Dispute open(Campaign campaign, DisputeOrigin origin, long openedBy, Long reviewId, Instant now) {
        CampaignStatus previousStatus = campaign.getStatus();
        campaign.openDispute(now);
        campaigns.save(campaign);
        outbox.statusChanged(campaign, previousStatus, now);
        Dispute dispute = disputes.saveAndFlush(new Dispute(campaign.getId(), origin, openedBy, reviewId, now));
        outbox.freezeEscrowForDispute(campaign, origin.name(), dispute.getId(), reviewId);
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("campaignId", campaign.getId());
        details.put("origin", origin.name());
        details.put("openedBy", openedBy);
        if (reviewId != null) {
            details.put("reviewId", reviewId);
        }
        details.put("evidenceDeadline", dispute.getEvidenceDeadline().toString());
        details.put("stateVersion", campaign.getStateVersion());
        audit.record("DISPUTE_OPENED", "dispute", dispute.getId(), details);
        String what = origin == DisputeOrigin.REJECTION ? "The brand rejected the delivered work" : "The campaign was "
                + "cancelled after work had started";
        String message = what + ", so a dispute was opened on campaign " + campaign.getName() + ". The payment stays "
                + "frozen. Both sides can add evidence for three days; then an admin decides how it is shared.";
        notifications.save(new Notification(campaign.getBrandId(), campaign.getId(), Notification.DISPUTE_OPENED, message));
        if (campaign.getCreatorId() != null) {
            notifications.save(new Notification(campaign.getCreatorId(), campaign.getId(), Notification.DISPUTE_OPENED,
                    message));
        }
        return dispute;
    }
}
