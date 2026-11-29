package com.flavors.campaign.messaging;

import com.flavors.campaign.entity.Campaign;
import com.flavors.campaign.entity.Campaign.ReleaseSource;
import com.flavors.contracts.MessageIds;
import com.flavors.contracts.commands.v1.AuthorizeReleaseV1;
import com.flavors.contracts.commands.v1.ClosePaymentWindowV1;
import com.flavors.contracts.commands.v1.FreezeEscrowV1;
import com.flavors.contracts.commands.v1.RefundEscrowV1;
import com.flavors.contracts.events.v1.CampaignActivatedV1;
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
     * Saga S5: the brand rejected the proof; payment freezes the escrow. Raises the campaign's version, since a rejection
     * changes no status but is a money-intent change.
     */
    public void freezeEscrowForRejection(Campaign campaign, long reviewId, Instant now) {
        campaign.bumpStateVersion(now);
        // No dispute exists yet (EEC-54): the command's disputeId stays null and a rejection only freezes the escrow.
        write(campaign, FreezeEscrowV1.TYPE, FreezeEscrowV1.VERSION, new FreezeEscrowV1(campaign.getId(), "REJECTION",
                null, reviewId, campaign.getStateVersion()));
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

    /** Saga S1: this charge activated the campaign. Payment uses it to repair a hold that did not commit. */
    public void activated(Campaign campaign, long chargeTransactionId, Instant now) {
        outbox.write(CampaignActivatedV1.TYPE, CampaignActivatedV1.VERSION, "campaign", String.valueOf(campaign.getId()),
                campaign.getStateVersion(), new CampaignActivatedV1(campaign.getId(), chargeTransactionId, now,
                        campaign.getStateVersion()));
    }

    private void write(Campaign campaign, String type, int version, Object payload) {
        UUID id = MessageIds.commandId(campaign.getId(), type, campaign.getStateVersion());
        outbox.writeOnce(id, type, version, "campaign", String.valueOf(campaign.getId()), campaign.getStateVersion(),
                payload);
    }
}
