package com.flavors.payment.service;

import com.flavors.payment.dto.EscrowResponse;
import com.flavors.payment.dto.PaymentResult;
import com.flavors.payment.dto.PaymentStartResponse;
import java.time.Duration;
import java.util.Optional;

/**
 * Paying for a campaign and holding the money in escrow (UC-F7.1). Payment never changes the campaign: it asks campaign
 * to activate and campaign decides under its own row lock, the lock the creator's answers and Timer B take (EEC-43), so a
 * payment and Timer B cannot both win (EEC-95 P2b, saga S1).
 */
public interface PaymentService {

    /**
     * The brand starts (or continues) paying for a campaign in AWAITING_PAYMENT. Idempotent per
     * {@code idempotencyKey} (NF-6): a retry returns the same attempt, and an open attempt is reused rather than
     * charged twice.
     *
     * @throws com.flavors.exception.CampaignNotFoundException   if the campaign is not this brand's
     * @throws com.flavors.exception.CampaignResponseStateException if the campaign can't be paid now
     */
    PaymentStartResponse startPayment(long brandId, long campaignId, String idempotencyKey);

    /**
     * Asks the provider for the payment's status and applies it: a paid payment is offered to campaign, which decides;
     * when it activates, the payment is held, otherwise it is recorded as received but not held. A failed one is recorded
     * and the campaign stays AWAITING_PAYMENT. Calling it again changes nothing (EX-F7.1.3). Empty when no payment has
     * this reference.
     */
    Optional<PaymentResult> reconcile(String reference);

    /**
     * Repairs a hold that did not commit: campaign activated for this charge (the {@code campaign.activated} event), but
     * payment has not recorded it. Idempotent.
     */
    void repairActivatedCharge(long chargeTransactionId);

    /** The reconciliation sweep: re-checks payments that are still PENDING and older than {@code olderThan}. */
    int reconcileOpenPayments(Duration olderThan);

    /** The escrow of a campaign of this brand. @throws com.flavors.exception.PaymentNotFoundException if none yet */
    EscrowResponse getEscrowForBrand(long brandId, long campaignId);

    /** The escrow of a campaign this creator received. @throws com.flavors.exception.PaymentNotFoundException if none yet */
    EscrowResponse getEscrowForCreator(long creatorId, long campaignId);
}
