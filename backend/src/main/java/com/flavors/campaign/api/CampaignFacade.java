package com.flavors.campaign.api;

import java.time.Instant;

/**
 * What the other packages (payment, proof) may ask of a campaign. Everything else in {@code com.flavors.campaign}
 * (entities, repositories, services) is internal and must not be used from outside the package; the architecture test
 * enforces that.
 *
 * <p>The methods are shaped like the calls the payment and proof services make over the network after the split
 * (docs/package-boundaries.md): small requests, answers as plain records, no entity ever crosses the line. Since
 * EEC-95 P2b none of them takes a lock for its caller: the money flow between campaign and payment is commands and events
 * (docs/EEC-95-money-flow-design.md), and these are only the synchronous reads and the activation decision.
 */
public interface CampaignFacade {

    // ---- payment: paying for a campaign (UC-F7.1) -------------------------------------------------------------
    // Since EEC-95 P2b no call here holds a campaign lock for the caller: payment and campaign no longer share a
    // transaction. Reads are plain reads, and the one write, activation, is decided by campaign in its own transaction.
    // Over the network these become InternalCampaignsV1 (payability, activation, release-authorization).

    /**
     * May this brand pay for the campaign now? A plain read; the answer can be stale by the time the charge is paid.
     *
     * @throws com.flavors.exception.CampaignNotFoundException if the campaign is not this brand's
     */
    CampaignPayability payability(long brandId, long campaignId, Instant now);

    /**
     * The campaign's name, parties and status, for the notifications and results payment writes when it applies the
     * provider's answer. A plain read.
     *
     * @throws com.flavors.exception.CampaignNotFoundException if there is no such campaign
     */
    CampaignPaymentState paymentState(long campaignId);

    /**
     * Saga S1, the decision point: this charge was paid. In its own transaction, under the campaign row lock, campaign
     * decides: ACTIVATED (AWAITING_PAYMENT inside the window, the agreed amount, no other charge activated it), a repeat
     * for the same charge (ALREADY_ACTIVATED), or REFUSED. Exactly one of {activation, Timer B} wins, decided at the moment
     * it is applied. Idempotent per charge.
     *
     * @throws com.flavors.exception.CampaignNotFoundException if there is no such campaign
     */
    ActivationResult activate(long campaignId, long chargeTransactionId, long amountCents);

    /**
     * Payment's last check before it dispatches a payout (saga S4): did campaign authorize this release? A plain read.
     *
     * @throws com.flavors.exception.CampaignNotFoundException if there is no such campaign
     */
    ReleaseAuthorizationState releaseAuthorization(long campaignId);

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
    // Since EEC-95 P2a the proof service is a separate deployable. It reads this through campaign's internal HTTP API
    // (InternalCampaignsV1); the call holds no lock for the caller, because no transaction spans the two services. The final
    // submit is the proof.submission-submitted event, handled by campaign.messaging.CampaignEventHandlers (saga S2).

    /** @throws com.flavors.exception.DeliveryProofNotFoundException if there is no such campaign */
    ProofCampaign proofCampaign(long campaignId);

}
