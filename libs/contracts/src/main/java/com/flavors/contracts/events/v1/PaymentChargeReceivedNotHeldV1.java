package com.flavors.contracts.events.v1;

import java.time.Instant;

/**
 * Payment (saga S1, S9): money arrived for a campaign that no longer accepts it (the window closed, or another charge
 * was already held). It is recorded and not held; it has to go back to the payer.
 *
 * @param refusalReason {@code NOT_AWAITING_PAYMENT}, {@code WINDOW_CLOSED}, {@code OTHER_CHARGE_ACTIVATED} or
 *                      {@code AMOUNT_MISMATCH}
 */
public record PaymentChargeReceivedNotHeldV1(long campaignId, long escrowId, long transactionId, long amountCents,
                                             String refusalReason, Instant receivedAt) {

    public static final String TYPE = "payment.charge-received-not-held";
    public static final int VERSION = 1;
}
