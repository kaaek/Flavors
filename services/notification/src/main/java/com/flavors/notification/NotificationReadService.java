package com.flavors.notification;

import com.flavors.entity.Notification;
import com.flavors.repository.NotificationRepository;
import com.flavors.platform.web.ProblemException;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Reads a user's own notifications and marks them as read (FR-F18.3, EX-F18.1.2). */
@Service
class NotificationReadService {

    /** The bell shows the latest ones; older ones stay stored. */
    static final int PAGE_SIZE = 50;

    private final NotificationRepository notifications;
    private final Clock clock;

    NotificationReadService(NotificationRepository notifications, Clock clock) {
        this.notifications = notifications;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    List<Notification> latest(long userId) {
        return notifications.findByUserIdOrderByCreatedAtDesc(userId, PageRequest.of(0, PAGE_SIZE));
    }

    @Transactional(readOnly = true)
    long unreadCount(long userId) {
        return notifications.countByUserIdAndReadAtIsNull(userId);
    }

    /** 404 when it does not exist or belongs to someone else, so ids of other users are not revealed. */
    @Transactional
    void markRead(long userId, long notificationId) {
        Notification notification = notifications.findByIdAndUserId(notificationId, userId)
                .orElseThrow(() -> new ProblemException(HttpStatus.NOT_FOUND, "Notification not found."));
        notification.markRead(Instant.now(clock));
    }

    @Transactional
    int markAllRead(long userId) {
        return notifications.markAllRead(userId, Instant.now(clock));
    }
}