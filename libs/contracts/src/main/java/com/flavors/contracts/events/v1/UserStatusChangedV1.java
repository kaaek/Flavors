package com.flavors.contracts.events.v1;

import java.time.Instant;

/**
 * Published by identity when a user's account status changes (for example ACTIVE to SUSPENDED). Services
 * that keep a replica of the user's status (creator search shows only ACTIVE users) update it from this
 * event; the monolith's tables are the source of truth until data ownership is split.
 *
 * @param userId    the user
 * @param status    the new status: {@code ACTIVE}, {@code SUSPENDED} or {@code PENDING_PROFILE}
 * @param changedAt when identity made the change
 * @param email     the account's email at the time of the change, so the notification service (EEC-103) can tell
 *                  the user without calling identity. Added in EEC-56: null in messages written before it
 */
public record UserStatusChangedV1(long userId, String status, Instant changedAt, String email) {

    public static final String TYPE = "identity.user-status-changed";
    public static final int VERSION = 1;
}
