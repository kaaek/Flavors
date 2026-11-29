package com.flavors.campaign.dto;

/**
 * What a cancel request did (UC-F9.1). Stored by the idempotency service, so a retry with the same key gets the same
 * answer.
 *
 * @param status         the campaign's status after the request ({@code CANCELLED}, or {@code DISPUTED} when work had started)
 * @param stage          {@code BEFORE_ACCEPTANCE}, {@code BEFORE_WORK}, {@code WORK_STARTED} or {@code NO_PROOF_BY_DEADLINE}
 * @param outcome        {@code NO_CHARGE}, {@code FULL_REFUND} or {@code DISPUTE_OPENED}; {@code DISPUTE_REQUIRED} when work
 *                       had started and no dispute process took the request (it is refused with a 409; the real
 *                       process always takes it)
 * @param warningIssued  the canceller got a warning on their profile (FR-F9.2)
 * @param refundPending  the brand's money is going back: payment executes the refund and campaign hears when it is done
 * @param cancellationId the recorded cancellation (FR-F9.5); null when the request was refused
 */
public record CancelCampaignResponse(long campaignId, String status, String stage, String outcome,
                                     boolean warningIssued, boolean refundPending, Long cancellationId) {

    /** The outcome of a request that needs the dispute process when none took it (never with the real one). */
    public static final String DISPUTE_REQUIRED = "DISPUTE_REQUIRED";

    public boolean disputeRequired() {
        return DISPUTE_REQUIRED.equals(outcome);
    }
}
