package com.flavors.contracts.commands.v1;

import java.time.Instant;

/**
 * Campaign to payment (saga S8, EEC-54): pay the creator her share of a decided dispute and return the rest to the brand.
 * Payment computes the amounts (S = amount x percent, HALF_UP; fee = 15% of S; refund = amount - S) and answers with
 * {@code payment.dispute-settled} when both halves are confirmed. A different decision for an escrow that already has one
 * is answered with {@code payment.command-rejected(DIFFERENT_SETTLEMENT_EXISTS)}.
 *
 * @param creatorSharePercent 0 to 100, final
 * @param campaignVersion     the campaign's {@code state_version} after the change
 */
public record SettleDisputeV1(long campaignId, long disputeId, int creatorSharePercent, long decidedBy,
                              Instant decidedAt, long campaignVersion) {

    public static final String TYPE = "payment.cmd.settle-dispute";
    public static final int VERSION = 1;
}
