package com.flavors.contracts.events.v1;

/** Payment (saga S3): a release operation exists for the escrow (campaign's authorization was executed). */
public record PaymentReleaseAuthorizedV1(long campaignId, long escrowId, long operationId, String source,
                                         long amountCents, long feeCents, long creatorNetCents) {

    public static final String TYPE = "payment.release-authorized";
    public static final int VERSION = 1;
}
