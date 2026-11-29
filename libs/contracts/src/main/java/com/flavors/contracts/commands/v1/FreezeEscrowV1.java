package com.flavors.contracts.commands.v1;

/**
 * Campaign to payment (saga S5): freeze the held escrow, because the brand rejected the proof (or, with EEC-55, a
 * cancellation after work started). Nothing can be released meanwhile: only campaign authorizes a release.
 *
 * @param reason          {@code REJECTION} or {@code CANCELLATION}
 * @param disputeId       the dispute this opens; null until disputes exist (EEC-54): today a rejection only freezes
 * @param reviewId        the rejecting review, when there is one
 * @param campaignVersion the campaign's {@code state_version} after the change
 */
public record FreezeEscrowV1(long campaignId, String reason, Long disputeId, Long reviewId, long campaignVersion) {

    public static final String TYPE = "payment.cmd.freeze-escrow";
    public static final int VERSION = 1;
}
