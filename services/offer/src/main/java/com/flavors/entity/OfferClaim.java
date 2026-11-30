package com.flavors.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import java.time.Instant;

@Entity
public class OfferClaim {

    public enum Status { UNUSED, REDEEMED }

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    private long offerId;

    @Column(columnDefinition = "bytea")
    private byte[] phoneEnc;

    private String phoneHash;
    private Instant consentAt;
    private String qrToken;

    @Enumerated(EnumType.STRING)
    private Status status;

    private Instant createdAt;

    protected OfferClaim() {
    }

    public OfferClaim(long offerId, byte[] phoneEnc, String phoneHash, String qrToken, Instant now) {
        this.offerId = offerId;
        this.phoneEnc = phoneEnc;
        this.phoneHash = phoneHash;
        this.consentAt = now;
        this.qrToken = qrToken;
        this.status = Status.UNUSED;
        this.createdAt = now;
    }

    public static boolean isQrToken(String token) {
        return token != null && token.matches("[A-Za-z0-9_-]{43}");
    }

    public Long getId() {
        return id;
    }

    public long getOfferId() {
        return offerId;
    }

    public String getQrToken() {
        return qrToken;
    }

    public Status getStatus() {
        return status;
    }

    public String getPhoneHash() {
        return phoneHash;
    }

    public void markRedeemed() {
        status = Status.REDEEMED;
    }
}
