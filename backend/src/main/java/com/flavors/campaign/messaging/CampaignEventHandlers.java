package com.flavors.campaign.messaging;

import com.flavors.campaign.api.CampaignStatus;
import com.flavors.campaign.entity.Campaign;
import com.flavors.campaign.repository.CampaignRepository;
import com.flavors.contracts.EventEnvelope;
import com.flavors.contracts.events.v1.CampaignProofSubmissionAcceptedV1;
import com.flavors.contracts.events.v1.CampaignProofSubmissionRefusedV1;
import com.flavors.contracts.events.v1.PaymentCommandRejectedV1;
import com.flavors.contracts.events.v1.PaymentEscrowRefundedV1;
import com.flavors.contracts.events.v1.PaymentPayoutConfirmedV1;
import com.flavors.contracts.events.v1.ProofSubmissionSubmittedV1;
import com.flavors.entity.Notification;
import com.flavors.platform.outbox.OutboxWriter;
import com.flavors.repository.NotificationRepository;
import com.flavors.service.AuditLogger;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * What campaign does with the messages it receives. Every method runs inside the consumer's inbox transaction
 * ({@code EventConsumer}), so its changes, its audit rows and the events it writes commit together, once per message.
 */
@Component
public class CampaignEventHandlers {

    private static final Logger LOGGER = LoggerFactory.getLogger(CampaignEventHandlers.class);

    /** Timer C: the brand has five days from the moment campaign accepts the proof (design S2). */
    static final Duration REVIEW_PERIOD = Duration.ofDays(5);

    private final CampaignRepository campaigns;
    private final OutboxWriter outbox;
    private final AuditLogger audit;
    private final NotificationRepository notifications;
    private final Clock clock;

    @Autowired
    public CampaignEventHandlers(CampaignRepository campaigns, OutboxWriter outbox, AuditLogger audit,
                                 NotificationRepository notifications) {
        this(campaigns, outbox, audit, notifications, Clock.systemUTC());
    }

    CampaignEventHandlers(CampaignRepository campaigns, OutboxWriter outbox, AuditLogger audit,
                          NotificationRepository notifications, Clock clock) {
        this.campaigns = campaigns;
        this.outbox = outbox;
        this.audit = audit;
        this.notifications = notifications;
        this.clock = clock;
    }

    /**
     * Saga S2. The proof service committed the creator's final submission. Under the campaign row lock campaign accepts
     * it (PROOF_SUBMITTED, Timer C starts) or refuses it, and tells proof either way; a refusal makes proof put the
     * submission back to a draft. The lock and the re-check are what keep a proof from being accepted after the
     * campaign moved on (a cancel, an expiry, another round).
     */
    public void onProofSubmitted(EventEnvelope<ProofSubmissionSubmittedV1> event) {
        ProofSubmissionSubmittedV1 submitted = event.payload();
        Campaign campaign = campaigns.findByIdForUpdate(submitted.campaignId()).orElse(null);
        if (campaign == null) {
            refuse(submitted, null, "The campaign does not exist.");
            return;
        }
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        boolean accepting = (campaign.getStatus() == CampaignStatus.ACTIVE
                || campaign.getStatus() == CampaignStatus.CORRECTIONS_REQUESTED)
                && campaign.currentProofRound() == submitted.round();
        if (accepting) {
            Instant deadline = now.plus(REVIEW_PERIOD);
            campaign.acceptProofSubmission(submitted.submissionId(), submitted.round(), now, deadline);
            audit.record("PROOF_SUBMISSION_ACCEPTED", "campaign", campaign.getId(), Map.of(
                    "submissionId", submitted.submissionId(), "round", submitted.round(),
                    "reviewDeadline", deadline.toString()));
            outbox.write(CampaignProofSubmissionAcceptedV1.TYPE, CampaignProofSubmissionAcceptedV1.VERSION,
                    "campaign", String.valueOf(campaign.getId()), campaign.getStateVersion(),
                    new CampaignProofSubmissionAcceptedV1(campaign.getId(), submitted.submissionId(),
                            submitted.round(), deadline));
        } else if (campaign.getStatus() == CampaignStatus.PROOF_SUBMITTED
                && campaign.getCurrentSubmissionId() != null
                && campaign.getCurrentSubmissionId() == submitted.submissionId()) {
            // The same submission again under another message id: it is already accepted, nothing changes.
            LOGGER.info("Proof submission {} of campaign {} was already accepted.", submitted.submissionId(),
                    campaign.getId());
        } else {
            refuse(submitted, campaign, "The campaign no longer accepts proof for round " + submitted.round()
                    + " (it is " + campaign.getStatus() + ").");
        }
    }

    private void refuse(ProofSubmissionSubmittedV1 submitted, Campaign campaign, String reason) {
        audit.record("PROOF_SUBMISSION_REFUSED", "campaign", submitted.campaignId(), Map.of(
                "submissionId", submitted.submissionId(), "round", submitted.round(), "reason", reason));
        outbox.write(CampaignProofSubmissionRefusedV1.TYPE, CampaignProofSubmissionRefusedV1.VERSION, "campaign",
                String.valueOf(submitted.campaignId()), campaign == null ? null : campaign.getStateVersion(),
                new CampaignProofSubmissionRefusedV1(submitted.campaignId(), submitted.submissionId(),
                        submitted.round(), reason));
    }

    /**
     * Saga S4. Payment confirmed the creator's payout: the campaign completes, once. The money has moved and is never
     * undone, whatever the campaign thinks: a state this handler cannot apply is parked (it fails, is retried and ends in
     * the dead-letter queue, with an error log operations alert on) rather than ignored.
     */
    public void onPayoutConfirmed(EventEnvelope<PaymentPayoutConfirmedV1> event) {
        PaymentPayoutConfirmedV1 confirmed = event.payload();
        Campaign campaign = campaigns.findByIdForUpdate(confirmed.campaignId()).orElseThrow(() ->
                new IllegalStateException("Payout confirmed for unknown campaign " + confirmed.campaignId()));
        if (campaign.getStatus() == CampaignStatus.COMPLETED) {
            return; // the same fact again: nothing changes
        }
        if ("DISPUTE_SHARE".equals(confirmed.kind()) && campaign.getStatus() == CampaignStatus.DISPUTED) {
            // EEC-54: the creator's half of a decided dispute reached her. The campaign completes on
            // payment.dispute-settled, when the brand's half (if any) is confirmed too (DisputeEventHandlers).
            return;
        }
        if (!"FULL_RELEASE".equals(confirmed.kind()) || campaign.getStatus() != CampaignStatus.PROOF_SUBMITTED
                || !campaign.isReleaseAuthorized()) {
            throw new IllegalStateException("A confirmed payout of kind " + confirmed.kind() + " (operation "
                    + confirmed.operationId() + ") cannot complete campaign " + campaign.getId() + " in state "
                    + campaign.getStatus() + (campaign.isReleaseAuthorized() ? "" : " without a release authorization")
                    + ". The money has moved; this needs a person.");
        }
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        campaign.completeAfterPayout(now);
        audit.record("CAMPAIGN_COMPLETED", "campaign", campaign.getId(), Map.of(
                "operationId", confirmed.operationId(), "escrowId", confirmed.escrowId(),
                "feeCents", confirmed.feeCents(), "creatorNetCents", confirmed.creatorNetCents()));
    }

    /**
     * Saga S6 (EEC-55). Payment returned the held escrow to the brand after a cancellation: the campaign is already
     * {@code CANCELLED}; this records how the money ended ({@code money_outcome = REFUNDED}), once, and tells both sides.
     * Anything it cannot apply is parked (fails, is retried, ends in the dead-letter queue with an alert), never ignored:
     * the money has moved.
     *
     * <p>The other refund reason, {@code REMOVED_BY_ADMIN}, belongs to the admin-removal story (EEC-57): it adds its case
     * to this switch when it lands. Until then such an event is parked.
     */
    public void onEscrowRefunded(EventEnvelope<PaymentEscrowRefundedV1> event) {
        PaymentEscrowRefundedV1 refunded = event.payload();
        Campaign campaign = campaigns.findByIdForUpdate(refunded.campaignId()).orElseThrow(() ->
                new IllegalStateException("Refund confirmed for unknown campaign " + refunded.campaignId()));
        switch (refunded.reason()) {
            case "CANCELLED_BEFORE_WORK", "NO_PROOF_BY_DEADLINE" -> confirmCancellationRefund(campaign, refunded);
            default -> throw new IllegalStateException("A refund of reason " + refunded.reason() + " (escrow "
                    + refunded.escrowId() + ") has no handler for campaign " + campaign.getId()
                    + ". The money has moved; this needs a person.");
        }
    }

    private void confirmCancellationRefund(Campaign campaign, PaymentEscrowRefundedV1 refunded) {
        if (campaign.getMoneyOutcome() == Campaign.MoneyOutcome.REFUNDED && campaign.getStatus() == CampaignStatus.CANCELLED) {
            return; // the same fact again: nothing changes
        }
        if (campaign.getStatus() != CampaignStatus.CANCELLED || campaign.getMoneyOutcome() != null
                || campaign.getAgreedPriceCents() == null || campaign.getAgreedPriceCents() != refunded.refundedCents()) {
            throw new IllegalStateException("A refund of " + refunded.refundedCents() + " cents (reason "
                    + refunded.reason() + ", escrow " + refunded.escrowId() + ") cannot be applied to campaign "
                    + campaign.getId() + " in state " + campaign.getStatus() + " with money outcome "
                    + campaign.getMoneyOutcome() + ". The money has moved; this needs a person.");
        }
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        campaign.confirmCancellationRefund(now);
        audit.record("CAMPAIGN_REFUND_CONFIRMED", "campaign", campaign.getId(), Map.of(
                "escrowId", refunded.escrowId(), "refundedCents", refunded.refundedCents(),
                "reason", refunded.reason(), "refundedAt", refunded.refundedAt().toString()));
        String message = "The payment for campaign " + campaign.getName() + " was refunded to the brand in full.";
        notifications.save(new Notification(campaign.getBrandId(), campaign.getId(), Notification.ESCROW_REFUNDED,
                message));
        if (campaign.getCreatorId() != null) {
            notifications.save(new Notification(campaign.getCreatorId(), campaign.getId(),
                    Notification.ESCROW_REFUNDED, message));
        }
    }

    /**
     * Payment refused a command for good (a contract violation, or a capability that does not exist yet). Recorded for the
     * audit trail and alerted on; nothing is undone.
     */
    public void onCommandRejected(EventEnvelope<PaymentCommandRejectedV1> event) {
        PaymentCommandRejectedV1 rejected = event.payload();
        LOGGER.error("ALERT: payment rejected command {} ({}) for campaign {}: {}", rejected.commandMessageId(),
                rejected.commandType(), rejected.campaignId(), rejected.reason());
        audit.record("PAYMENT_COMMAND_REJECTED", "campaign", rejected.campaignId(), Map.of(
                "commandMessageId", rejected.commandMessageId(), "commandType", rejected.commandType(),
                "reason", rejected.reason()));
    }
}
