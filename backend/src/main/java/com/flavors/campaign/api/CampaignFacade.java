package com.flavors.campaign.api;

import java.time.Instant;

/**
 * What the other packages (payment, proof) may ask of a campaign. Everything else in {@code com.flavors.campaign}
 * (entities, repositories, services) is internal and must not be used from outside the package; the architecture test
 * enforces that.
 *
 * <p>The methods are shaped like the calls the payment and proof services will make over the network after the split
 * (docs/package-boundaries.md): small requests, answers as plain records, no entity ever crosses the line. Until then
 * they run in the caller's transaction, so a method that "locks" holds the campaign row lock until that transaction ends,
 * exactly as the direct repository call did.
 */
public interface CampaignFacade {

    // ---- payment: paying for a campaign (UC-F7.1) -------------------------------------------------------------

    /**
     * Locks the campaign row of this brand and checks it can be paid now: AWAITING_PAYMENT and inside the payment
     * window. Starting a payment attempt.
     *
     * @throws com.flavors.exception.CampaignNotFoundException      if the campaign is not this brand's
     * @throws com.flavors.exception.CampaignResponseStateException if it can't be paid now
     */
    PayableCampaign lockPayableCampaign(long brandId, long campaignId, Instant now);

    /**
     * Locks the campaign row and checks it is still AWAITING_PAYMENT inside the payment window. A replayed
     * Idempotency-Key returns an old attempt, so this is checked again before the checkout opens.
     *
     * @throws com.flavors.exception.CampaignNotFoundException      if there is no such campaign
     * @throws com.flavors.exception.CampaignResponseStateException if the window has closed
     */
    void assertPayableNow(long campaignId, Instant now);

    /**
     * Locks the campaign row and reads it: applying the provider's answer. The lock is what makes a late payment and
     * Timer B take turns.
     *
     * @throws com.flavors.exception.CampaignNotFoundException if there is no such campaign
     */
    CampaignPaymentState lockForPaymentUpdate(long campaignId);

    /** True while the brand may still pay: Timer B has not run out. Call it after {@link #lockForPaymentUpdate}. */
    boolean isPaymentWindowOpen(long campaignId, Instant now);

    /** The provider confirmed the payment in time: AWAITING_PAYMENT becomes ACTIVE (FR-F7.4). Under the lock. */
    void activate(long campaignId, Instant now);

    /**
     * The campaign must be this brand's; reading its escrow.
     *
     * @throws com.flavors.exception.CampaignNotFoundException otherwise
     */
    void requireOwnedByBrand(long brandId, long campaignId);

    /**
     * The campaign must be one the creator received (a draft that names her is not hers to see yet).
     *
     * @throws com.flavors.exception.CampaignNotFoundException otherwise
     */
    void requireReceivedByCreator(long creatorId, long campaignId);

    // ---- proof: delivering the work (UC-F5.1) ------------------------------------------------------------------
    // Since EEC-95 P2a the proof service is a separate deployable. It reads these through campaign's internal HTTP API
    // (InternalCampaignsV1); neither call holds a lock for the caller, because no transaction spans the two services.

    /** @throws com.flavors.exception.DeliveryProofNotFoundException if there is no such campaign */
    ProofCampaign proofCampaign(long campaignId);

    /**
     * The creator sent the final proof for {@code round}. INTERIM partial saga (EEC-95 P2a, replaced by the
     * {@code proof.submission-submitted} outbox event in P2b): the proof service has already committed the submission
     * and now asks campaign to accept it. In its own transaction, under the campaign row lock, this re-checks that the
     * campaign still accepts proof for that round, then moves it to PROOF_SUBMITTED and starts Timer C counting.
     *
     * <p>Idempotent: if the campaign is already PROOF_SUBMITTED for this round, nothing changes and the current state is
     * returned, so the proof service can repeat the call after a timeout.
     *
     * @return the campaign as it is now
     * @throws com.flavors.exception.DeliveryProofNotFoundException if there is no such campaign
     * @throws com.flavors.exception.DeliveryProofConflictException if the campaign no longer accepts proof for this
     *         round (cancelled, expired, another round, ...); nothing was changed
     */
    ProofCampaign acceptProofSubmission(long campaignId, int round, Instant submittedAt, Instant reviewDeadline);
}
