package com.flavors.entity;

import com.flavors.enums.SocialAccountStatus;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import org.hibernate.annotations.Immutable;

/** Read-only account data for campaign eligibility checks. */
@Entity
@Immutable
public class SocialAccount {

    @Id
    private Long id;

    @Column(nullable = false)
    private Long creatorId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private SocialAccountStatus status;

    protected SocialAccount() {
    }
}
