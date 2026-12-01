package com.flavors.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import java.time.Instant;
import org.hibernate.annotations.CreationTimestamp;

/**
 * The legacy write mapping for the shared {@code notification} table (V5), used until these writers move to events.
 */
@Entity
public class Notification {

    /** A brand sent the creator a campaign request (UC-F3.1). */
    public static final String CAMPAIGN_REQUEST = "CAMPAIGN_REQUEST";
    public static final String CAMPAIGN_ACCEPTED = "CAMPAIGN_ACCEPTED";
    public static final String CAMPAIGN_REJECTED = "CAMPAIGN_REJECTED";
    public static final String COUNTER_OFFER_RECEIVED = "COUNTER_OFFER_RECEIVED";
    public static final String COUNTER_OFFER_APPROVED = "COUNTER_OFFER_APPROVED";
    public static final String COUNTER_OFFER_DECLINED = "COUNTER_OFFER_DECLINED";
    public static final String CAMPAIGN_RESPONSE_EXPIRED = "CAMPAIGN_RESPONSE_EXPIRED";
    /** The brand's payment is held in escrow and the campaign is active (both sides, FR-F7.3, FR-F7.4). */
    public static final String ESCROW_HELD = "ESCROW_HELD";
    /** Timer B ran out: nothing was charged (both sides, FR-F7.6). */
    public static final String CAMPAIGN_PAYMENT_EXPIRED = "CAMPAIGN_PAYMENT_EXPIRED";
    /** The campaign was cancelled by the brand or the creator (both sides, UC-F9.1). */
    public static final String CAMPAIGN_CANCELLED = "CAMPAIGN_CANCELLED";
    /** The brand's payment went back to it after a cancellation (both sides, FR-F9.2, FR-F9.4). */
    public static final String ESCROW_REFUNDED = "ESCROW_REFUNDED";
    /** The brand moved the last posting date (the creator, FR-F9.4). */
    public static final String POSTING_DATE_EXTENDED = "POSTING_DATE_EXTENDED";
    /** A dispute opened on the campaign: the brand rejected the work, or a cancellation came after it started (both sides, FR-F8.1). */
    public static final String DISPUTE_OPENED = "DISPUTE_OPENED";
    /** The other side added evidence to the dispute (the other party, FR-F8.3). */
    public static final String DISPUTE_EVIDENCE_ADDED = "DISPUTE_EVIDENCE_ADDED";
    /** The admin decided the dispute (both sides, FR-F8.5). */
    public static final String DISPUTE_DECIDED = "DISPUTE_DECIDED";
        /** The brand approved the proof (the creator, FR-F18.1). */
    public static final String PROOF_APPROVED = "PROOF_APPROVED";
    /** The brand rejected the proof and a dispute opened (the creator, FR-F18.1). */
    public static final String PROOF_REJECTED = "PROOF_REJECTED";
    /** The brand asked for corrections (the creator, FR-F18.1). */
    public static final String PROOF_CORRECTIONS_REQUESTED = "PROOF_CORRECTIONS_REQUESTED";
    /** The payment reached the creator (both sides, FR-F18.1). */
    public static final String PAYMENT_RELEASED = "PAYMENT_RELEASED";
        /** Day 5 passed without a brand decision: the payment is released automatically (both sides, FR-F18.4). */
    public static final String PAYMENT_AUTO_RELEASE = "PAYMENT_AUTO_RELEASE";
    /** The money of the decision moved and the campaign is complete (both sides, FR-F8.6). */
    public static final String DISPUTE_SETTLED = "DISPUTE_SETTLED";
    public static final String CAMPAIGN_ESCROW_INCONSISTENCY = "CAMPAIGN_ESCROW_INCONSISTENCY";
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false)
    private Long userId;

    /** The campaign to open from the notification. */
    private Long campaignId;

    @Column(nullable = false)
    private String type;

    @Column(nullable = false)
    private String message;

    /** Empty while unread. */
    private Instant readAt;

    @CreationTimestamp
    @Column(nullable = false, updatable = false)
    private Instant createdAt;

    /** For JPA only. */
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

    public Long getUserId() {
        return userId;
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
}
