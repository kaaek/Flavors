package com.flavors.campaign.service.impl;

import com.flavors.campaign.api.CampaignStatus;
import com.flavors.campaign.entity.Campaign;
import com.flavors.campaign.enums.CancellationOutcome;
import com.flavors.campaign.enums.CancellationStage;
import com.flavors.campaign.service.CampaignCancellationService.Side;
import java.time.LocalDate;

/**
 * The stage rules of UC-F9.1 as one pure function of the campaign, who asks and today's date in Beirut. The cancel request
 * evaluates it under the campaign row lock; the "what would cancelling do" read evaluates it without a lock.
 *
 * <p>"Work started" (FR-F9.3) is the Beirut date past the start date, or a final proof that campaign accepted
 * ({@code current_submission_id}; drafts do not count). Past the start date means after it: on the start date itself work
 * has not started yet. The design leaves this exact rule to EEC-55.
 */
final class CancellationRules {

    private CancellationRules() {
    }

    enum Kind {
        /** Cancel the campaign. */
        CANCEL,
        /** Work started: the dispute process takes it (FR-F9.3). */
        NEEDS_DISPUTE,
        /** Refused: the campaign is in a state nothing can cancel it from. */
        BLOCKED
    }

    /**
     * @param refundReason         the {@code RefundEscrow} reason, or null when no escrow is held
     * @param closePaymentWindow   tell payment to close the brand's open payment attempts (cancelled before payment)
     * @param warnCanceller        the canceller gets a profile warning (FR-F9.2)
     * @param workStartedBecause   {@code START_DATE_PASSED} or {@code PROOF_SUBMITTED}, for the audit entry
     * @param message              why a request is blocked, or what the dispute process will do with it
     */
    record Plan(Kind kind, CancellationStage stage, CancellationOutcome outcome, boolean warnCanceller,
                String refundReason, boolean closePaymentWindow, String workStartedBecause, String message) {

        static Plan cancel(CancellationStage stage, CancellationOutcome outcome, boolean warn, String refundReason,
                           boolean closePaymentWindow) {
            return new Plan(Kind.CANCEL, stage, outcome, warn, refundReason, closePaymentWindow, null, null);
        }

        static Plan blocked(String message) {
            return new Plan(Kind.BLOCKED, null, null, false, null, false, null, message);
        }

        static Plan needsDispute(String because) {
            return new Plan(Kind.NEEDS_DISPUTE, CancellationStage.WORK_STARTED, CancellationOutcome.DISPUTE_OPENED, false,
                    null, false, because, "Work on this campaign has started, so cancelling it opens a dispute: the "
                    + "payment stays frozen and an admin decides how it is shared.");
        }
    }

    static Plan plan(Campaign campaign, Side side, LocalDate today) {
        if (campaign.isReleaseAuthorized()) {
            // Design Q5: approval (or Timer C) accepted the work and the payout may be in flight, so the release is
            // irrevocable: no cancel, and no dispute either.
            return Plan.blocked("The payment for this campaign is already authorized for release, so it can no longer be "
                    + "cancelled.");
        }
        return switch (campaign.getStatus()) {
            case DRAFT, AWAITING_CREATOR_RESPONSE, COUNTERED, AWAITING_CREATOR_RECONFIRMATION -> side == Side.BRAND
                    ? Plan.cancel(CancellationStage.BEFORE_ACCEPTANCE, CancellationOutcome.NO_CHARGE, false, null, false)
                    : Plan.blocked("You answer a request by rejecting it or making a counter-offer. "
                            + "You can cancel once you have accepted it.");
            case AWAITING_PAYMENT -> Plan.cancel(CancellationStage.BEFORE_WORK, CancellationOutcome.NO_CHARGE, true, null,
                    true);
            case ACTIVE -> active(campaign, side, today);
            case CORRECTIONS_REQUESTED, PROOF_SUBMITTED -> Plan.needsDispute("PROOF_SUBMITTED");
            case DISPUTED -> Plan.blocked("This campaign is already in the dispute process.");
            case COMPLETED -> Plan.blocked("This campaign is completed.");
            case CANCELLED -> Plan.blocked("This campaign is already cancelled.");
            case REMOVED -> Plan.blocked("This campaign was removed.");
            case REJECTED, DECLINED, EXPIRED -> Plan.blocked("This request already ended (" + campaign.getStatus() + ").");
        };
    }

    private static Plan active(Campaign campaign, Side side, LocalDate today) {
        // FR-F9.4: no proof by the last posting date. The brand cancels (instead of its one extension) with a full refund
        // and no warning. For the creator the date passing means work started and nothing was delivered: a dispute.
        if (side == Side.BRAND && noProofByDeadline(campaign, today)) {
            return Plan.cancel(CancellationStage.NO_PROOF_BY_DEADLINE, CancellationOutcome.FULL_REFUND, false,
                    "NO_PROOF_BY_DEADLINE", false);
        }
        if (workStarted(campaign, today)) {
            return Plan.needsDispute(campaign.getCurrentSubmissionId() != null ? "PROOF_SUBMITTED" : "START_DATE_PASSED");
        }
        return Plan.cancel(CancellationStage.BEFORE_WORK, CancellationOutcome.FULL_REFUND, true, "CANCELLED_BEFORE_WORK",
                false);
    }

    /** The Beirut date is past the start date, or campaign accepted a final proof (FR-F9.3). */
    static boolean workStarted(Campaign campaign, LocalDate today) {
        return campaign.getCurrentSubmissionId() != null
                || (campaign.getStartDate() != null && today.isAfter(campaign.getStartDate()));
    }

    /** ACTIVE, no proof accepted, and the Beirut date is past the last posting date (FR-F9.4). */
    static boolean noProofByDeadline(Campaign campaign, LocalDate today) {
        return campaign.getStatus() == CampaignStatus.ACTIVE
                && campaign.getCurrentSubmissionId() == null
                && campaign.getLastPostingDate() != null
                && today.isAfter(campaign.getLastPostingDate());
    }
}
