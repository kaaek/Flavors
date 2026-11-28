package com.flavors.payment.api;

import java.util.Optional;

/**
 * What the other packages (campaign) may ask of payment. Everything else in {@code com.flavors.payment} (entities,
 * repositories, services, the provider adapters) is internal and must not be used from outside the package; the
 * architecture test enforces that.
 *
 * <p>The methods follow the commands of the money-flow design (docs/package-boundaries.md): <em>campaign decides,
 * payment executes</em>. The campaign takes its decision under its own row lock and then asks payment to carry out the
 * money side: authorize a release, freeze the escrow, close the payment window. Payment never decides from campaign
 * state on its own. Until the services are split the calls run in the caller's transaction (so the escrow change and
 * the campaign change still commit or roll back together); after the split each one becomes a command with the same
 * arguments.
 *
 * <p>Refunds (EEC-54, 55, 57) will land here as one more command, next to {@link #freezeEscrowForRejection}.
 */
public interface PaymentFacade {

    // ---- queries ----------------------------------------------------------------------------------------------

    /** The status of the campaign's escrow, empty while no payment has been started. */
    Optional<EscrowStatus> escrowStatus(long campaignId);

    /** The status of the campaign's payout (release operation), empty while no release has been authorized. */
    Optional<PayoutStatus> payoutStatus(long campaignId);

    // ---- commands: campaign -> payment -------------------------------------------------------------------------

    /**
     * Timer B closed the payment window (or the campaign was cancelled before it was paid): payment closes its
     * unfinished charge attempts, so a late answer is recorded as not held. Joins the campaign's transaction.
     *
     * @return false, changing nothing, when an escrow exists and is no longer PENDING: the campaign must not expire
     */
    boolean closePaymentWindow(long campaignId);

    /**
     * Authorizes the release of the escrow for the latest approved proof, joining the review transaction.
     *
     * @return true only when a new operation was created; an identical authorization returns false
     */
    boolean authorizeApprovedRelease(long campaignId, long submissionId, long reviewId);

    /** Timer C: authorizes the release after the review deadline, in a new transaction; false if no longer eligible. */
    boolean authorizeOverdueRelease(long campaignId);

    /** Joins the rejection transaction; true only on HELD to FROZEN, false for an identical frozen retry. */
    boolean freezeEscrowForRejection(long campaignId, long submissionId, long reviewId);

    /** Recovers persisted approvals that have no release operation, one transaction per candidate. */
    int recoverApprovedReleases();
}
