package com.flavors.payment.enums;

/** The durable reason for an ordinary full release. Timer C never invents a brand approval. */
public enum ReleaseAuthorizationSource {
    APPROVAL,
    TIMER_C,
    /** EEC-54: the admin's decision on a dispute; the release is the creator's share, not the whole escrow. */
    DISPUTE_DECISION
}
