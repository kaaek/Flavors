package com.flavors.contracts.events.v1;

import java.time.Instant;

/**
 * Payment (saga S4): the creator's payout is confirmed by the provider. Campaign applies it once: PROOF_SUBMITTED to
 * COMPLETED. Money is never undone, whatever campaign thinks.
 *
 * @param kind {@code FULL_RELEASE} (approval or Timer C) or {@code DISPUTE_SHARE} (EEC-54: the creator's half of a decided dispute; campaign only acknowledges it, and completes on {@code payment.dispute-settled})
 */
public record PaymentPayoutConfirmedV1(long campaignId, long escrowId, long operationId, String kind, long feeCents,
                                       long creatorNetCents, Instant confirmedAt) {

    public static final String TYPE = "payment.payout-confirmed";
    public static final int VERSION = 1;
}
