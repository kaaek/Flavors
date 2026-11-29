package com.flavors.campaign.enums;

/** What opened a dispute; the values of the {@code dispute.origin} check in V5 (FR-F8.1). */
public enum DisputeOrigin {
    /** The brand rejected the delivered work. */
    REJECTION,
    /** Either side cancelled after work started (FR-F9.3, EX-F8.1.1). */
    CANCELLATION
}
