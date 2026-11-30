package com.flavors.repository;

import com.flavors.entity.Notification;
import org.springframework.data.jpa.repository.JpaRepository;

/** Writes to the shared notification table. Reading them (and marking them as read) is EEC-59. */
public interface NotificationRepository extends JpaRepository<Notification, Long> {
}
