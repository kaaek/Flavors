package com.flavors.notification.api;

import com.flavors.entity.Notification;

/** Compatibility port for writers that still store a notification in their own transaction. */
public interface NotificationWritePort {

    <S extends Notification> S save(S notification);
}
