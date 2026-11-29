package com.flavors.campaign.messaging;

import com.flavors.campaign.api.CampaignStatus;
import com.flavors.campaign.entity.Campaign;
import com.flavors.campaign.entity.Campaign.ReleaseSource;
import com.flavors.contracts.MessageIds;
import com.flavors.contracts.commands.v1.AuthorizeReleaseV1;
import com.flavors.contracts.commands.v1.ClosePaymentWindowV1;
import com.flavors.contracts.commands.v1.FreezeEscrowV1;
import com.flavors.contracts.commands.v1.RefundEscrowV1;
import com.flavors.contracts.commands.v1.SettleDisputeV1;
import com.flavors.contracts.events.v1.CampaignActivatedV1;
import com.flavors.contracts.events.v1.CampaignProofSubmissionAcceptedV1;
import com.flavors.contracts.events.v1.CampaignProofSubmissionRefusedV1;
import com.flavors.contracts.events.v1.CampaignStatusChangedV1;
import com.flavors.platform.outbox.OutboxWriter;
import java.time.Instant;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * Where campaign turns a decision into the commands payment executes and the events others hear. Every method joins the
 * caller's transaction (the outbox writer requires one), so the decision, its audit row and its message commit together,
 * and a message is never sent for a decision that rolled back.
 *
 * <p>Commands carry the campaign's {@code state_version} after the change and a deterministic message id
 * ({@code MessageIds.commandId}): writing the same command twice (a replayed review) is a no-op, and payment drops a
 * command whose version is not newer than the last one it applied (money-flow design section 2, conventions).
 */
@Component
public class CampaignOutbox {

    private final OutboxWriter outbox;

    public CampaignOutbox(OutboxWriter outbox) {
        this.outbox = outbox;
    }

    /**
     * Saga S3: makes the release irrevocable on the campaign (it refuses everything but COMPLETED from now on) and tells
     * payment to execute it.
     *
     * @param reviewId the approving review; null for Timer C
     */
    public void authorizeRelease(Campaign campaign, ReleaseSource source, long submissionId, Long reviewId, Instant now) {
        campaign.authorizeRelease(source, submissionId, reviewId, now);
        write(campaign, AuthorizeReleaseV1.TYPE, AuthorizeReleaseV1.VERSION, new AuthorizeReleaseV1(campaign.getId(),
                submissionId, reviewId, source.name(), campaign.getAgreedPriceCents(), now, campaign.getStateVersion()));
    }

    /**
     * Saga S5 (EEC-54): a dispute opened (the brand rejected the proof, or a cancellation came after work started); payment
     * freezes the escrow. The caller already opened the dispute on the campaign ({@code Campaign.openDispute} raised the
     * version), so the command carries the version that goes with the DISPUTED status.
     *
     * @param origin   {@code REJECTION} or {@code CANCELLATION}
     * @param reviewId the rejecting review; null for a cancellation
     */
    public void freezeEscrowForDispute(Campaign campaign, String origin, long disputeId, Long reviewId) {
        write(campaign, FreezeEscrowV1.TYPE, FreezeEscrowV1.VERSION, new FreezeEscrowV1(campaign.getId(), origin,
                disputeId, reviewId, campaign.getStateVersion()));
    }

    /**
     * Saga S8 (EEC-54): the admin decided the creator's share; payment pays it (less the 15% fee, on the share only) and
     * returns the rest. The caller already decided the dispute on the campaign (the version went up).
     */
    public void settleDispute(Campaign campaign, long disputeId, int creatorSharePercent, long adminId,
                              Instant decidedAt) {
        write(campaign, SettleDisputeV1.TYPE, SettleDisputeV1.VERSION, new SettleDisputeV1(campaign.getId(), disputeId,
                creatorSharePercent, adminId, decidedAt, campaign.getStateVersion()));
    }

    /** Saga S1b: Timer B (or a cancellation before payment) ended the payment window; payment closes its open attempts. */
    public void closePaymentWindow(Campaign campaign, String reason) {
        write(campaign, ClosePaymentWindowV1.TYPE, ClosePaymentWindowV1.VERSION,
                new ClosePaymentWindowV1(campaign.getId(), reason, campaign.getStateVersion()));
    }

    /**
     * Saga S6 (EEC-55): the campaign was cancelled with a full refund (before work started, or no proof by the last
     * posting date). Campaign decided the money outcome; payment executes it and answers with
     * {@code payment.escrow-refunded}. The amount is the whole escrow, which activation checked equals the agreed price.
     *
     * @param reason {@code CANCELLED_BEFORE_WORK} or {@code NO_PROOF_BY_DEADLINE}
     */
    public void refundEscrowForCancellation(Campaign campaign, String reason, long cancellationId) {
        write(campaign, RefundEscrowV1.TYPE, RefundEscrowV1.VERSION, new RefundEscrowV1(campaign.getId(), reason,
                campaign.getAgreedPriceCents(), cancellationId, campaign.getStateVersion()));
    }

    /** Saga S7: return the full escrow after admin removal of a funded campaign. */
    public void refundRemovedCampaign(Campaign campaign) {
        write(campaign, RefundEscrowV1.TYPE, RefundEscrowV1.VERSION, new RefundEscrowV1(campaign.getId(),
                "REMOVED_BY_ADMIN", campaign.getAgreedPriceCents(), null, campaign.getStateVersion()));
    }

    /** Saga S1: this charge activated the campaign. Payment uses it to repair a hold that did not commit. */
    public void activated(Campaign campaign, long chargeTransactionId, Instant now) {
        outbox.write(CampaignActivatedV1.TYPE, CampaignActivatedV1.VERSION, "campaign", String.valueOf(campaign.getId()),
                campaign.getStateVersion(), new CampaignActivatedV1(campaign.getId(), chargeTransactionId, now,
                        campaign.getStateVersion()));
    }

    /** The caller already transitioned the campaign and advanced its state version. */
    public void statusChanged(Campaign campaign, CampaignStatus previousStatus, Instant now) {
        outbox.write(CampaignStatusChangedV1.TYPE, CampaignStatusChangedV1.VERSION, "campaign",
                String.valueOf(campaign.getId()), campaign.getStateVersion(),
                new CampaignStatusChangedV1(campaign.getId(), campaign.getBrandId(), campaign.getCreatorId(),
                        campaign.getName(), previousStatus.name(), campaign.getStatus().name(),
                        campaign.getStateVersion(), now));
    }

    void proofSubmissionAccepted(Campaign campaign, long submissionId, int round, Instant deadline) {
        outbox.write(CampaignProofSubmissionAcceptedV1.TYPE, CampaignProofSubmissionAcceptedV1.VERSION,
                "campaign", String.valueOf(campaign.getId()), campaign.getStateVersion(),
                new CampaignProofSubmissionAcceptedV1(campaign.getId(), submissionId, round, deadline));
    }

    void proofSubmissionRefused(long campaignId, Long campaignVersion, long submissionId, int round, String reason) {
        outbox.write(CampaignProofSubmissionRefusedV1.TYPE, CampaignProofSubmissionRefusedV1.VERSION, "campaign",
                String.valueOf(campaignId), campaignVersion,
                new CampaignProofSubmissionRefusedV1(campaignId, submissionId, round, reason));
    }

    private void write(Campaign campaign, String type, int version, Object payload) {
        UUID id = MessageIds.commandId(campaign.getId(), type, campaign.getStateVersion());
        outbox.writeOnce(id, type, version, "campaign", String.valueOf(campaign.getId()), campaign.getStateVersion(),
                payload);
    }
}
