package com.flavors.contracts.events.v1;

import java.time.Instant;

/** Payment (saga S1): the provider ended a charge attempt without payment. The campaign stays AWAITING_PAYMENT. */
public record PaymentChargeFailedV1(long campaignId, long transactionId, Instant failedAt) {

    public static final String TYPE = "payment.charge-failed";
    public static final int VERSION = 1;
}
