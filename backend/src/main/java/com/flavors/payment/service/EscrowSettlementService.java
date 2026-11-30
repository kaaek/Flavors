package com.flavors.payment.service;

import com.flavors.contracts.commands.v1.SettleDisputeV1;
import com.flavors.payment.entity.EscrowPayment;
import java.util.UUID;

/**
 * Payment executes a decided dispute (EEC-54, money-flow design saga S8): the creator's share is released (less the 15% fee,
 * which applies to the share only) and the rest goes back to the brand. Campaign decided the share under its own lock;
 * payment computes the cents once, from the escrow, and carries both halves out under its own escrow lock.
 */
public interface EscrowSettlementService {

    /**
     * The {@code SettleDispute} command, run in the consumer's inbox transaction. Creates the settlement row and one
     * operation per non-empty half (the payout of the share, the refund of the rest), freezing a still-HELD escrow first.
     * Idempotent: the same decision again changes nothing, another one is answered with {@code command-rejected}.
     */
    void settleDispute(UUID messageId, SettleDisputeV1 command);

    /** Executes due refunds using the local demo simulation. Providers that cannot refund stay pending. */
    int processPendingRefunds();

    /** @return true when the provider returned the money and it was recorded */
    boolean processRefund(long operationId);

    /**
     * Called by whoever just confirmed one half (the payout or the refund), inside its transaction and with the escrow row
     * already locked: when both halves are confirmed, the escrow gets its final amounts, once, and campaign is told.
     */
    void finalizeIfComplete(EscrowPayment escrow);
}
