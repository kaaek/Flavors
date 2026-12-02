package com.flavors.repository;

import com.flavors.entity.Notification;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/** The shared notification table. This service serves the reads and marks notifications as read (EEC-59). */
public interface NotificationRepository extends JpaRepository<Notification, Long> {

    /** "My notifications, newest first" (the index in V5 serves it). */
    List<Notification> findByUserIdOrderByCreatedAtDesc(Long userId);

    /** The same, limited to one page. */
    List<Notification> findByUserIdOrderByCreatedAtDesc(Long userId, Pageable pageable);

    long countByUserIdAndReadAtIsNull(Long userId);

    /** Filtering by the owner too means a user can never reach another user's notification. */
    Optional<Notification> findByIdAndUserId(Long id, Long userId);

    @Modifying
    @Query("update Notification n set n.readAt = :now where n.userId = :userId and n.readAt is null")
    int markAllRead(@Param("userId") Long userId, @Param("now") Instant now);
}