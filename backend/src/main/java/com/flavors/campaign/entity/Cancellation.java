package com.flavors.campaign.entity;

import com.flavors.campaign.enums.CancellationOutcome;
import com.flavors.campaign.enums.CancellationStage;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import java.time.Instant;

/**
 * One row per cancellation: who cancelled, at which stage and with what outcome (table {@code cancellation}, V3, FR-F9.5).
 * Immutable: a cancellation is a fact. Written in the same transaction as the status change.
 */
@Entity
public class Cancellation {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, updatable = false)
    private Long campaignId;

    @Column(nullable = false, updatable = false)
    private Long cancelledBy;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 30, updatable = false)
    private CancellationStage stage;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20, updatable = false)
    private CancellationOutcome outcome;

    @Column(nullable = false, updatable = false)
    private Instant createdAt;

    protected Cancellation() {
    }

    public Cancellation(long campaignId, long cancelledBy, CancellationStage stage, CancellationOutcome outcome,
                        Instant createdAt) {
        this.campaignId = campaignId;
        this.cancelledBy = cancelledBy;
        this.stage = stage;
        this.outcome = outcome;
        this.createdAt = createdAt;
    }

    public Long getId() {
        return id;
    }

    public Long getCampaignId() {
        return campaignId;
    }

    public Long getCancelledBy() {
        return cancelledBy;
    }

    public CancellationStage getStage() {
        return stage;
    }

    public CancellationOutcome getOutcome() {
        return outcome;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }
}
