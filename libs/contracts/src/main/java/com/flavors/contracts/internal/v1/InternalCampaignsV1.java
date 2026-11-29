package com.flavors.contracts.internal.v1;

import java.time.Instant;

/**
 * The campaign's internal API (EEC-95). Same protection as {@link InternalUsersV1}: never routed by the gateway,
 * guarded by the shared {@code X-Flavors-Internal-Key}. Money-flow design section 3.5.
 *
 * <pre>
 * GET  /internal/campaigns/{id}/proof-context          -> 200 ProofContext | 404                       (proof; a read)
 * GET  /internal/campaigns/{id}/payability?brandId=    -> 200 Payability | 404                         (payment; a read, no lock)
 *      "May this brand pay for this campaign now?" 404 when it is not this brand's campaign. No lock is held: the answer can
 *      be stale by the time the charge is paid, which is harmless, because activation is where the decision is made.
 * POST /internal/campaigns/{id}/activation  Activation -> 200 ActivationResult | 404                   (payment; idempotent per charge)
 *      "This charge was paid." Campaign locks its row and decides: ACTIVATED, ALREADY_ACTIVATED (a repeat for the same
 *      charge) or REFUSED. A refusal is permanent: campaign status only moves forward and the payment deadline never moves.
 * GET  /internal/campaigns/{id}/release-authorization  -> 200 ReleaseAuthorization | 404              (payment; a read)
 *      Payment's last check before it dispatches a payout. It must answer authorized=true with the same source and
 *      submission or review; anything else, a timeout or an outage included, means payment does not dispatch (fail closed).
 * </pre>
 *
 * The interim {@code POST /internal/campaigns/{id}/proof-submitted} call of EEC-95 P2a is gone: the final submit is now the
 * {@code proof.submission-submitted} event (saga S2).
 */
public final class InternalCampaignsV1 {

    public static final String KEY_HEADER = InternalUsersV1.KEY_HEADER;

    private InternalCampaignsV1() {
    }

    /** @param status a {@code CampaignStatus} name, for example {@code ACTIVE} */
    public record ProofContext(long id, String name, String status, Long brandId, Long creatorId,
                               int currentProofRound, Instant proofReviewDeadline, boolean screenshotsRequired) {
    }

    /**
     * @param payable            true only in AWAITING_PAYMENT inside the payment window
     * @param status             a {@code CampaignStatus} name
     * @param agreedPriceCents   what the escrow must hold
     * @param campaignVersion    the campaign's {@code state_version}
     */
    public record Payability(boolean payable, String status, Long agreedPriceCents, Instant paymentDeadline,
                             long brandId, Long creatorId, String name, long campaignVersion) {
    }

    /** @param chargeTransactionId payment's id of the paid charge, the idempotency key; amountCents what was paid */
    public record Activation(long chargeTransactionId, long amountCents) {
    }

    /**
     * @param outcome {@code ACTIVATED}, {@code ALREADY_ACTIVATED} or {@code REFUSED}
     * @param reason  for REFUSED: {@code NOT_AWAITING_PAYMENT}, {@code WINDOW_CLOSED}, {@code OTHER_CHARGE_ACTIVATED} or
     *                {@code AMOUNT_MISMATCH}; otherwise null
     */
    public record ActivationResult(String outcome, String reason, String status, long campaignVersion) {
    }

    /**
     * @param authorized  true once campaign made the release irrevocable
     * @param source      {@code APPROVAL}, {@code TIMER_C} or {@code DISPUTE_DECISION} (null when not authorized)
     * @param submissionId the proof submission the release is for (null for a dispute decision)
     * @param reviewId    the approving review (null for TIMER_C and for a dispute decision)
     * @param creatorId   who the money is paid to (payment derives the payout destination from it)
     * @param disputeId   the decided dispute, for {@code DISPUTE_DECISION}; null otherwise (added by EEC-54)
     * @param creatorSharePercent the admin's decision, 0 to 100, for {@code DISPUTE_DECISION}; null otherwise (EEC-54)
     */
    public record ReleaseAuthorization(boolean authorized, String source, Long submissionId, Long reviewId,
                                       Long creatorId, long agreedPriceCents, long campaignVersion, Long disputeId,
                                       Integer creatorSharePercent) {
    }
}
