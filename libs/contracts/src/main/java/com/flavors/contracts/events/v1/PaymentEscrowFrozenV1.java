package com.flavors.contracts.events.v1;

import java.time.Instant;

/** Payment (saga S5): the escrow is FROZEN, as campaign commanded. */
public record PaymentEscrowFrozenV1(long campaignId, long escrowId, Instant frozenAt, long campaignVersion) {

    public static final String TYPE = "payment.escrow-frozen";
    public static final int VERSION = 1;
}
