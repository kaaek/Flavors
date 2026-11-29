package com.flavors.payment.api;

import java.util.Optional;

/**
 * What the other packages (campaign) may read of payment. Everything else in {@code com.flavors.payment} (entities,
 * repositories, services, the provider adapters) is internal and must not be used from outside the package; the
 * architecture test enforces that.
 *
 * <p>Since EEC-95 P2b there are no commands here: <em>campaign decides, payment executes</em>, and the commands travel as
 * events on the broker ({@code AuthorizeRelease}, {@code FreezeEscrow}, {@code ClosePaymentWindow}, with {@code RefundEscrow}
 * and {@code SettleDispute} for EEC-54, 55 and 57, all in {@code libs/contracts}) and are executed by payment's consumer.
 * What is left are two plain reads, which become calls to payment's API after the split.
 */
public interface PaymentFacade {

    /** The status of the campaign's escrow, empty while no payment has been started. */
    Optional<EscrowStatus> escrowStatus(long campaignId);

    /** The status of the campaign's payout (release operation), empty while no release has been authorized. */
    Optional<PayoutStatus> payoutStatus(long campaignId);
}
