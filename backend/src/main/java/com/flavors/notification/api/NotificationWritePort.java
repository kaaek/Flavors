package com.flavors.notification.api;

import com.flavors.entity.Notification;

/** Compatibility port for writers that still store a notification in their own transaction. */
public interface NotificationWritePort {

    <S extends Notification> S save(S notification);

    /** Writes an in-app alert for each active administrator in the caller's transaction. */
    void alertAdmins(long campaignId, String type, String message);
}
