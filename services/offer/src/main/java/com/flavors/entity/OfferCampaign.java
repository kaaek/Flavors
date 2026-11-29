package com.flavors.entity;

import com.flavors.campaign.api.CampaignStatus;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import org.hibernate.annotations.Immutable;

/** Read-only campaign fields the offer needs while both services share a database. */
@Entity
@Immutable
@Table(name = "campaign")
public class OfferCampaign {

    @Id
    private Long id;
    private Long brandId;
    private Long creatorId;
    @Enumerated(EnumType.STRING)
    private CampaignStatus status;

    protected OfferCampaign() {
    }

    public Long getBrandId() {
        return brandId;
    }

    public Long getCreatorId() {
        return creatorId;
    }

    public CampaignStatus getStatus() {
        return status;
    }
}
