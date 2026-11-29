package com.flavors.contracts.commands.v1;

/**
 * CONTRACT ONLY (saga S6 and S7, EEC-55 and EEC-57): return the held escrow to the brand. Nothing in campaign emits it
 * yet, because cancellation and removal do not exist in code. Payment answers it with
 * {@code payment.command-rejected(REFUND_NOT_IMPLEMENTED)} until a refund provider exists (design decision Q2).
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
