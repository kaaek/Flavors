package com.flavors.contracts.events.v1;

import java.time.Instant;

/** Payment (saga S1): the escrow is HELD. */
public record PaymentEscrowHeldV1(long campaignId, long escrowId, long amountCents, long chargeTransactionId,
                                  Instant heldAt) {

    public static final String TYPE = "payment.escrow-held";
    public static final int VERSION = 1;
}
