package com.flavors.controller;

import com.flavors.platform.security.CurrentUser;
import com.flavors.repository.NotificationRepository;
import java.time.Instant;
import java.util.List;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class NotificationController {

    private final NotificationRepository notifications;

    public NotificationController(NotificationRepository notifications) {
        this.notifications = notifications;
    }

    @GetMapping("/api/notifications")
    List<NotificationResponse> inbox(@AuthenticationPrincipal CurrentUser user) {
        return notifications.findByUserIdOrderByCreatedAtDescIdDesc(user.id()).stream()
                .map(n -> new NotificationResponse(n.getId(), n.getCampaignId(), n.getType(), n.getMessage(),
                        n.getReadAt(), n.getCreatedAt()))
                .toList();
    }

    public record NotificationResponse(long id, Long campaignId, String type, String message, Instant readAt,
                                       Instant createdAt) {
    }
}
