package com.flavors.entity;

import com.flavors.campaign.api.CampaignStatus;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import org.hibernate.annotations.Immutable;

/** Offer's campaign projection. The inbox consumer is its only runtime writer. */
@Entity
@Immutable
@Table(name = "offer_campaign_status")
public class OfferCampaignStatus {

    @Id
    private Long campaignId;
    private Long brandId;
    private Long creatorId;
    @Enumerated(EnumType.STRING)
    private CampaignStatus status;

    protected OfferCampaignStatus() {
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
