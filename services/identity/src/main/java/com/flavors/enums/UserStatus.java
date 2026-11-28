package com.flavors.enums;

/** Suspended users can't log in (FR-F19.12, FR-F21.2). Un-suspending is out of the MVP. */
public enum UserStatus {
    ACTIVE,
    SUSPENDED,
    /** Created by identity for a registration in progress: the profile service has not finished yet (EEC-95 §1.3). */
    PENDING_PROFILE
}