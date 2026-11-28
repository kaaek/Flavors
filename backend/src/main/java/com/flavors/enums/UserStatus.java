package com.flavors.enums;

/** Suspended users can't log in (FR-F19.12, FR-F21.2). Un-suspending is out of the MVP. */
public enum UserStatus {
    ACTIVE,
    SUSPENDED,
    /** Identity created the account, but the brand or creator profile is not finished yet (EEC-95 §1.3). */
    PENDING_PROFILE
}