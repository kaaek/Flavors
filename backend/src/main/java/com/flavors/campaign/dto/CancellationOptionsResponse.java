package com.flavors.campaign.dto;

import java.time.Instant;
import java.time.LocalDate;

/**
 * What cancelling this campaign would do right now, for the Cancel button and its message (UC-F9.1), and, once it was
 * cancelled, how. A plain read: the cancel request decides again under the campaign lock.
 *
 * @param canCancel           the cancel request would be accepted (it may still lose a race)
 * @param stage               the stage a cancel would fall in; null when it cannot be cancelled at all
 * @param outcome             {@code NO_CHARGE}, {@code FULL_REFUND} or {@code DISPUTE_OPENED} (work started: cancelling opens a dispute); null when blocked
 * @param warnsCanceller      the one who cancels gets a warning on their profile
 * @param blockedReason       why a cancel is refused (a release already authorized, ...); for work started, what the dispute will do
 * @param canExtendPosting    the brand may move the last posting date now (no proof by the deadline, not used yet)
 * @param cancellation        how the campaign was cancelled; null when it was not
 */
public record CancellationOptionsResponse(boolean canCancel, String stage, String outcome, boolean warnsCanceller,
                                          String blockedReason, boolean canExtendPosting,
                                          boolean postingExtensionUsed, LocalDate lastPostingDate,
                                          Cancelled cancellation) {

    /** @param cancelledBy {@code BRAND} or {@code CREATOR}; @param refunded the money is back with the brand */
    public record Cancelled(String cancelledBy, String stage, String outcome, Instant cancelledAt, boolean refunded) {
    }
}
