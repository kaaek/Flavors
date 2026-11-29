package com.flavors.contracts.events.v1;

import java.time.Instant;

/** Payment (saga S4): the escrow is RELEASED with these final amounts (fee + creatorNet + refunded = amount). */
public record PaymentEscrowReleasedV1(long campaignId, long escrowId, long feeCents, long creatorNetCents,
                                      long refundedCents, Instant releasedAt) {

    public static final String TYPE = "payment.escrow-released";
    public static final int VERSION = 1;
}
