package com.flavors.contracts.commands.v1;

/**
 * Saga S6 and S7: return the held escrow to the brand.
 * EEC-57 supports admin-removal refunds through the demo
 * provider. Other refund reasons require their respective
 * implementations.
 *
 * @param reason          {@code CANCELLED_BEFORE_WORK}, {@code NO_PROOF_BY_DEADLINE} or {@code REMOVED_BY_ADMIN}
 * @param amountCents     the full escrow amount
 * @param cancellationId  the cancellation row, when there is one
 * @param campaignVersion the campaign's {@code state_version} after the change
 */
public record RefundEscrowV1(long campaignId, String reason, long amountCents, Long cancellationId,
                             long campaignVersion) {

    public static final String TYPE = "payment.cmd.refund-escrow";
    public static final int VERSION = 1;
}
