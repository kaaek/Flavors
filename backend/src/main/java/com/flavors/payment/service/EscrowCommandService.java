package com.flavors.payment.service;

import com.flavors.contracts.commands.v1.AuthorizeReleaseV1;
import com.flavors.contracts.commands.v1.ClosePaymentWindowV1;
import com.flavors.contracts.commands.v1.FreezeEscrowV1;
import java.util.UUID;
import com.flavors.contracts.commands.v1.RefundEscrowV1;

/**
 * Payment executes what campaign decided (EEC-95 P2b; docs/EEC-95-money-flow-design.md sections 2 and 3.2). Each method is
 * one command from the {@code flavors.commands} exchange and runs inside the consumer's inbox transaction, so a duplicate
 * delivery is dropped before it gets here and a failure leaves no trace.
 *
 * <p>Every command is <em>level-triggered and versioned</em>: it states the full intended money outcome and carries the
 * campaign's version, and payment applies it only if that version is newer than the last one it applied to the escrow. A
 * stale or repeated command is acknowledged and dropped. Payment never decides anything from campaign state.
 *
 * <p>A command that cannot be applied yet (its escrow is still PENDING because the hold lags) throws
 * {@link com.flavors.platform.messaging.RetryLaterException}: the consumer retries it later, it is never rejected or lost.
 * One that can never be applied is answered with {@code payment.command-rejected}.
 */
public interface EscrowCommandService {

    /** Saga S3: create the release operation for the held escrow (V10's snapshot of the 15% fee). */
    void authorizeRelease(UUID messageId, AuthorizeReleaseV1 command);

    /** Saga S5: freeze the held escrow. */
    void freezeEscrow(UUID messageId, FreezeEscrowV1 command);

    /** Saga S1b: close the unfinished charge attempts of a campaign whose payment window is over. */
    void closePaymentWindow(UUID messageId, ClosePaymentWindowV1 command);
    void refundEscrow(UUID messageId, RefundEscrowV1 command);

    /**
     * A command whose capability does not exist yet (refund, settle: EEC-54, 55, 57): answered with
     * {@code payment.command-rejected} so campaign and operations see it, and nothing moves.
     */
    void rejectUnsupported(UUID messageId, String commandType, long campaignId, String reason);
}
