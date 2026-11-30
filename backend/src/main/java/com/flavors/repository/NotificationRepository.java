package com.flavors.repository;

import com.flavors.entity.Notification;
import com.flavors.notification.api.NotificationWritePort;
import org.springframework.data.jpa.repository.JpaRepository;

public interface NotificationRepository extends JpaRepository<Notification, Long>, NotificationWritePort {

    @Override
    <S extends Notification> S save(S notification);
}
