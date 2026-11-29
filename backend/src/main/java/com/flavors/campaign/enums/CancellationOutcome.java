package com.flavors.campaign.enums;

/** What a cancellation did with the money; the values of the {@code cancellation.outcome} check in V3 (FR-F9.5). */
public enum CancellationOutcome {
    /** Nothing was ever charged (or the payment window was closed before the brand paid). */
    NO_CHARGE,
    /** The held escrow goes back to the brand in full; payment executes the refund. */
    FULL_REFUND,
    /** The cancellation opened a dispute (EEC-54; not reachable until the dispute process exists). */
    DISPUTE_OPENED
}
