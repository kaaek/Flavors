package com.flavors.contracts.events.v1;

import java.time.Instant;

/** CONTRACT ONLY (saga S6, S7; EEC-55 and EEC-57): the escrow was returned to the brand and is REFUNDED. */
public record PaymentEscrowRefundedV1(long campaignId, long escrowId, long refundedCents, String reason,
                                      Instant refundedAt) {

    public static final String TYPE = "payment.escrow-refunded";
    public static final int VERSION = 1;
}
