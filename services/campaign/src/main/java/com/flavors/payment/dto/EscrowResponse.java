package com.flavors.payment.dto;

import com.flavors.payment.api.EscrowStatus;
import com.flavors.payment.api.PayoutStatus;
import com.flavors.payment.enums.ReleaseAuthorizationSource;
import com.flavors.payment.enums.PaymentTransactionStatus;
import java.time.Instant;

/** The escrow of one campaign as the brand and the creator see it (FR-F7.7). Money is integer cents. */
public record EscrowResponse(
        Long campaignId,
        EscrowStatus status,
        long amountCents,
        Instant heldAt,
        Instant releasedAt,
        Instant updatedAt,
        Long feeCents,
        Long creatorNetCents,
        PayoutStatus payoutStatus,
        ReleaseAuthorizationSource authorizationSource,
        Instant authorizedAt,
        Instant submittedAt,
        Instant confirmedAt,
        Boolean simulated,
        boolean payoutAvailable,
        boolean payoutNeedsReview,
        Long creatorGrossCents,
        long refundedCents,
        MoneyOutcome moneyOutcome,
        PaymentTransactionStatus chargeStatus,
        String refundStatus,
        Long refundAmountCents,
        boolean refundRetrying,
        SettlementStatus settlementStatus,
        boolean collectionSimulated) {

    public enum MoneyOutcome { RELEASED, REFUNDED, SPLIT }

    public enum SettlementStatus { PENDING, SETTLED }

    /** Source compatibility for callers constructing the previous escrow-only response. */
    public EscrowResponse(Long campaignId, EscrowStatus status, long amountCents, Instant heldAt,
                          Instant releasedAt, Instant updatedAt) {
        this(campaignId, status, amountCents, heldAt, releasedAt, updatedAt,
                null, null, null, null, null, null, null, null, false, false,
                null, 0, null, null, null, null, false, null, false);
    }
}
