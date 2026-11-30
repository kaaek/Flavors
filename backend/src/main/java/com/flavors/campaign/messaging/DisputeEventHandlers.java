package com.flavors.campaign.messaging;

import com.flavors.campaign.api.CampaignStatus;
import com.flavors.campaign.entity.Campaign;
import com.flavors.campaign.entity.Campaign.MoneyOutcome;
import com.flavors.campaign.entity.Dispute;
import com.flavors.campaign.repository.CampaignRepository;
import com.flavors.campaign.repository.DisputeRepository;
import com.flavors.contracts.EventEnvelope;
import com.flavors.contracts.events.v1.PaymentDisputeSettledV1;
import com.flavors.entity.Notification;
import com.flavors.notification.api.NotificationWritePort;
import com.flavors.service.AuditLogger;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Saga S8, campaign's half of the end (EEC-54). Runs inside the consumer's inbox transaction, so its changes commit once
 * per message. The money has moved when this arrives and is never undone: a fact this handler cannot apply is parked (it
 * fails, is retried, and ends in the dead-letter queue with an error log operations alert on), never ignored.
 */
@Component
public class DisputeEventHandlers {

    private final CampaignRepository campaigns;
    private final DisputeRepository disputes;
    private final AuditLogger audit;
    private final NotificationWritePort notifications;
    private final Clock clock;

    @Autowired
    public DisputeEventHandlers(CampaignRepository campaigns, DisputeRepository disputes, AuditLogger audit,
                                NotificationWritePort notifications) {
        this(campaigns, disputes, audit, notifications, Clock.systemUTC());
    }

    DisputeEventHandlers(CampaignRepository campaigns, DisputeRepository disputes, AuditLogger audit,
                         NotificationWritePort notifications, Clock clock) {
        this.campaigns = campaigns;
        this.disputes = disputes;
        this.audit = audit;
        this.notifications = notifications;
        this.clock = clock;
    }

    /**
     * Payment confirmed both halves of the decided split: the dispute is settled and the campaign completes, once (design
     * Q4a: a settled dispute goes to COMPLETED for any share), with {@code money_outcome} {@code SPLIT}, {@code RELEASED}
     * (100%) or {@code REFUNDED} (0%).
     */
    public void onDisputeSettled(EventEnvelope<PaymentDisputeSettledV1> event) {
        PaymentDisputeSettledV1 settled = event.payload();
        Campaign campaign = campaigns.findByIdForUpdate(settled.campaignId()).orElseThrow(() ->
                new IllegalStateException("A dispute settled for unknown campaign " + settled.campaignId()));
        Dispute dispute = disputes.findByCampaignId(settled.campaignId()).orElseThrow(() ->
                new IllegalStateException("A settlement arrived for campaign " + settled.campaignId()
                        + ", which has no dispute. The money has moved; this needs a person."));
        if (dispute.getId() == settled.disputeId() && dispute.isSettled() && campaign.getStatus() == CampaignStatus.COMPLETED) {
            return; // the same fact again: nothing changes
        }
        long price = campaign.getAgreedPriceCents() == null ? -1 : campaign.getAgreedPriceCents();
        if (dispute.getId() != settled.disputeId() || dispute.isOpen() || campaign.getStatus() != CampaignStatus.DISPUTED
                || dispute.getCreatorSharePercent() != settled.creatorSharePercent()
                || settled.creatorShareCents() + settled.refundedCents() != price
                || settled.feeCents() + settled.creatorNetCents() != settled.creatorShareCents()) {
            throw new IllegalStateException("A settlement of dispute " + settled.disputeId() + " (" + settled.creatorSharePercent()
                    + "%, share " + settled.creatorShareCents() + ", refunded " + settled.refundedCents() + ") cannot be "
                    + "applied to campaign " + campaign.getId() + " in state " + campaign.getStatus() + " with its dispute "
                    + dispute.getStatus() + " at " + dispute.getCreatorSharePercent() + "%. The money has moved; this "
                    + "needs a person.");
        }
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        MoneyOutcome outcome = settled.creatorSharePercent() == 100 ? MoneyOutcome.RELEASED
                : settled.creatorSharePercent() == 0 ? MoneyOutcome.REFUNDED : MoneyOutcome.SPLIT;
        dispute.markSettled(settled.settledAt() == null ? now : settled.settledAt());
        campaign.completeAfterDispute(outcome, now);
        audit.record("DISPUTE_SETTLED", "dispute", dispute.getId(), Map.of(
                "campaignId", campaign.getId(), "creatorSharePercent", settled.creatorSharePercent(),
                "creatorShareCents", settled.creatorShareCents(), "feeCents", settled.feeCents(),
                "creatorNetCents", settled.creatorNetCents(), "refundedCents", settled.refundedCents(),
                "moneyOutcome", outcome.name()));
        String message = "The dispute on campaign " + campaign.getName() + " is settled: the creator received "
                + cents(settled.creatorNetCents()) + " after the platform fee, and the brand was refunded "
                + cents(settled.refundedCents()) + ". The campaign is complete.";
        notifications.save(new Notification(campaign.getBrandId(), campaign.getId(), Notification.DISPUTE_SETTLED, message));
        if (campaign.getCreatorId() != null) {
            notifications.save(new Notification(campaign.getCreatorId(), campaign.getId(), Notification.DISPUTE_SETTLED,
                    message));
        }
    }

    private static String cents(long cents) {
        return String.format("$%d.%02d", cents / 100, cents % 100);
    }
}
