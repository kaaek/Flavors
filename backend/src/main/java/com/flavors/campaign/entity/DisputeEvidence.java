package com.flavors.campaign.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import java.time.Instant;
import org.hibernate.annotations.CreationTimestamp;

/** One piece of evidence from one side of a dispute: text, a link, or both (table {@code dispute_evidence}, V5, FR-F8.3). Immutable. */
@Entity
public class DisputeEvidence {

    public static final int MAX_TEXT_LENGTH = 2000;
    public static final int MAX_LINK_LENGTH = 2048;

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, updatable = false)
    private Long disputeId;

    @Column(nullable = false, updatable = false)
    private Long submittedBy;

    @Column(updatable = false)
    private String text;

    @Column(updatable = false, length = MAX_LINK_LENGTH)
    private String link;

    @CreationTimestamp
    @Column(nullable = false, updatable = false)
    private Instant createdAt;

    /** For JPA only. */
    protected DisputeEvidence() {
    }

    public DisputeEvidence(long disputeId, long submittedBy, String text, String link) {
        if (text == null && link == null) {
            throw new IllegalArgumentException("Evidence needs text, a link, or both.");
        }
        this.disputeId = disputeId;
        this.submittedBy = submittedBy;
        this.text = text;
        this.link = link;
    }

    public Long getId() {
        return id;
    }

    public Long getDisputeId() {
        return disputeId;
    }

    public Long getSubmittedBy() {
        return submittedBy;
    }

    public String getText() {
        return text;
    }

    public String getLink() {
        return link;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }
}
