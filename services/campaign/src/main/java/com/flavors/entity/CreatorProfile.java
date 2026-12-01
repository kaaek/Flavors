package com.flavors.entity;

import com.flavors.enums.VerificationStatus;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import org.hibernate.annotations.Immutable;

/** Read-only profile data for campaign lookup and display. */
@Entity
@Immutable
public class CreatorProfile {

    @Id
    private Long userId;

    @Column(nullable = false)
    private String displayName;

    @Column(nullable = false)
    private String foodCategory;

    @Column(nullable = false)
    private String location;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private VerificationStatus verificationStatus;

    protected CreatorProfile() {
    }

    public Long getUserId() {
        return userId;
    }

    public String getDisplayName() {
        return displayName;
    }

    public String getFoodCategory() {
        return foodCategory;
    }

    public String getLocation() {
        return location;
    }

    public VerificationStatus getVerificationStatus() {
        return verificationStatus;
    }
}
