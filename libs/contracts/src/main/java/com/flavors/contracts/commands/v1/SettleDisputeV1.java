package com.flavors.contracts.commands.v1;

import java.time.Instant;

/**
 * CONTRACT ONLY (saga S8, EEC-54): pay the creator her share of a decided dispute and return the rest to the brand.
 * Payment computes the amounts (S = amount x percent, HALF_UP; fee = 15% of S; refund = amount - S). Nothing in campaign
 * emits it yet; payment answers it with {@code payment.command-rejected(SETTLEMENT_NOT_IMPLEMENTED)}.
 *
 * @param creatorSharePercent 0 to 100, final
 * @param campaignVersion     the campaign's {@code state_version} after the change
 */
public record SettleDisputeV1(long campaignId, long disputeId, int creatorSharePercent, long decidedBy,
                              Instant decidedAt, long campaignVersion) {

    public static final String TYPE = "payment.cmd.settle-dispute";
    public static final int VERSION = 1;
}
