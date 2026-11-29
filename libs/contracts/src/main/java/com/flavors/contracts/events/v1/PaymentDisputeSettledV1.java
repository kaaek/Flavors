package com.flavors.contracts.events.v1;

import java.time.Instant;

/** Payment to campaign (saga S8, EEC-54): both halves of a dispute split are confirmed; campaign records the outcome. */
public record PaymentDisputeSettledV1(long campaignId, long disputeId, int creatorSharePercent, long creatorShareCents,
                                      long feeCents, long creatorNetCents, long refundedCents, Instant settledAt) {

    public static final String TYPE = "payment.dispute-settled";
    public static final int VERSION = 1;
}
