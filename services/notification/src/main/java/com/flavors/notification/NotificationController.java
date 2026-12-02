package com.flavors.notification;

import com.flavors.entity.Notification;
import com.flavors.platform.security.CurrentUser;
import java.time.Instant;
import java.util.List;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The bell's API. Any signed-in user (brand, creator) sees only their own notifications: the user id always
 * comes from the token, never from the request. Under /api/** the platform already refuses anonymous callers.
 */
@RestController
@RequestMapping("/api/notifications")
class NotificationController {

    /** What the screen needs; campaignId lets it open the campaign (FR-F18.3), null for events without one. */
    record NotificationResponse(long id, Long campaignId, String type, String message, boolean read,
                                Instant createdAt) {

        static NotificationResponse from(Notification n) {
            return new NotificationResponse(n.getId(), n.getCampaignId(), n.getType(), n.getMessage(),
                    n.getReadAt() != null, n.getCreatedAt());
        }
    }

    record UnreadCount(long count) {
    }

    private final NotificationReadService service;

    NotificationController(NotificationReadService service) {
        this.service = service;
    }

    @GetMapping
    List<NotificationResponse> mine(@AuthenticationPrincipal CurrentUser user) {
        return service.latest(user.id()).stream().map(NotificationResponse::from).toList();
    }

    @GetMapping("/unread-count")
    UnreadCount unreadCount(@AuthenticationPrincipal CurrentUser user) {
        return new UnreadCount(service.unreadCount(user.id()));
    }

    @PostMapping("/{id}/read")
    ResponseEntity<Void> markRead(@AuthenticationPrincipal CurrentUser user, @PathVariable long id) {
        service.markRead(user.id(), id);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/read-all")
    ResponseEntity<Void> markAllRead(@AuthenticationPrincipal CurrentUser user) {
        service.markAllRead(user.id());
        return ResponseEntity.noContent().build();
    }
}