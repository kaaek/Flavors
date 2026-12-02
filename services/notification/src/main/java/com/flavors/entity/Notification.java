package com.flavors.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import java.time.Instant;
import org.hibernate.annotations.CreationTimestamp;

/** An in-app notification in the shared notification table (V5). */
@Entity
public class Notification {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false)
    private Long userId;

    private Long campaignId;

    @Column(nullable = false)
    private String type;

    @Column(nullable = false)
    private String message;

    private Instant readAt;

    @CreationTimestamp
    @Column(nullable = false, updatable = false)
    private Instant createdAt;

    protected Notification() {
    }

    public Notification(Long userId, Long campaignId, String type, String message) {
        this.userId = userId;
        this.campaignId = campaignId;
        this.type = type;
        this.message = message;
    }

    public Long getId() {
        return id;
    }

    public Long getCampaignId() {
        return campaignId;
    }

    public String getType() {
        return type;
    }

    public String getMessage() {
        return message;
    }

    public Instant getReadAt() {
        return readAt;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }
        public Long getUserId() {
        return userId;
    }

    /** Marks it read; a second call keeps the first time. */
    public void markRead(Instant when) {
        if (readAt == null) {
            readAt = when;
        }
    }
}
