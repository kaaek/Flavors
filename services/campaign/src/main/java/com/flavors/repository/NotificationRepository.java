package com.flavors.repository;

import com.flavors.entity.Notification;
import com.flavors.notification.api.NotificationWritePort;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

public interface NotificationRepository extends JpaRepository<Notification, Long>, NotificationWritePort {

    @Override
    <S extends Notification> S save(S notification);

    @Override
    @Modifying
    @Query(value = """
            insert into notification (user_id, campaign_id, type, message)
            select id, :campaignId, :type, :message from app_user where role = 'ADMIN' and status = 'ACTIVE'
            """, nativeQuery = true)
    void alertAdmins(long campaignId, String type, String message);
}
