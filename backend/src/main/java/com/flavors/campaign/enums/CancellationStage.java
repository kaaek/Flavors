package com.flavors.campaign.enums;

/** Where a campaign was when it was cancelled; the values of the {@code cancellation.stage} check in V3 (FR-F9.1 to F9.4). */
public enum CancellationStage {
    /** The creator had not accepted: the brand cancels freely and is not charged (FR-F9.1). */
    BEFORE_ACCEPTANCE,
    /** Accepted, work not started: the brand is refunded if it paid, the canceller is warned (FR-F9.2). */
    BEFORE_WORK,
    /** Work started: the cancellation goes to the dispute process (FR-F9.3, EEC-54). */
    WORK_STARTED,
    /** No proof by the last posting date: the brand cancels instead of extending, and is fully refunded (FR-F9.4). */
    NO_PROOF_BY_DEADLINE
}
