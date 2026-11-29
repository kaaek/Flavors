package com.flavors.contracts.commands.v1;

import java.time.Instant;

/**
 * Campaign to payment (saga S3): release the escrow to the creator. Campaign has already made the authorization
 * irrevocable (release_authorized_at is set), so payment only executes it.
 *
 * @param submissionId    the approved (or overdue) proof submission
 * @param reviewId        the brand's approval; null when Timer C authorized (it writes no review)
 * @param source          {@code APPROVAL} or {@code TIMER_C}
 * @param amountCents     the agreed price: payment releases only when the held escrow has exactly this amount
 * @param campaignVersion the campaign's {@code state_version} after the change
 */
public record AuthorizeReleaseV1(long campaignId, long submissionId, Long reviewId, String source, long amountCents,
                                 Instant authorizedAt, long campaignVersion) {

    public static final String TYPE = "payment.cmd.authorize-release";
    public static final int VERSION = 1;
}
