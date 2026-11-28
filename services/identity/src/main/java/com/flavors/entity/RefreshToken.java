package com.flavors.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import java.time.Instant;
import java.util.UUID;

/**
 * One opaque refresh token (table {@code refresh_token}, V14). Only its SHA-256 hash is stored. A token is
 * used once: refreshing marks it {@code rotatedAt} and issues the next one in the same {@code familyId}.
 * Presenting a token that was already rotated means it was copied, so the whole family is revoked.
 */
@Entity
public class RefreshToken {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false)
    private Long userId;

    @Column(nullable = false)
    private UUID familyId;

    @Column(nullable = false)
    private String tokenHash;

    /** True for an admin session that passed the second factor; the refreshed access token keeps it. */
    @Column(nullable = false)
    private boolean mfa;

    @Column(nullable = false, updatable = false)
    private Instant issuedAt;

    @Column(nullable = false)
    private Instant expiresAt;

    private Instant rotatedAt;

    private Instant revokedAt;

    protected RefreshToken() {
    }

    public RefreshToken(Long userId, UUID familyId, String tokenHash, boolean mfa, Instant issuedAt,
                        Instant expiresAt) {
        this.userId = userId;
        this.familyId = familyId;
        this.tokenHash = tokenHash;
        this.mfa = mfa;
        this.issuedAt = issuedAt;
        this.expiresAt = expiresAt;
    }

    public boolean isUsableAt(Instant time) {
        return rotatedAt == null && revokedAt == null && expiresAt.isAfter(time);
    }

    public void markRotated(Instant time) {
        rotatedAt = time;
    }

    public Long getId() {
        return id;
    }

    public Long getUserId() {
        return userId;
    }

    public UUID getFamilyId() {
        return familyId;
    }

    public boolean isMfa() {
        return mfa;
    }

    public Instant getRotatedAt() {
        return rotatedAt;
    }

    public Instant getRevokedAt() {
        return revokedAt;
    }

    public Instant getExpiresAt() {
        return expiresAt;
    }
}
