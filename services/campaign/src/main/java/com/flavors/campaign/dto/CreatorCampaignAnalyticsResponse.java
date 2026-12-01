package com.flavors.campaign.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.flavors.campaign.api.CampaignStatus;
import java.math.BigDecimal;

public record CreatorCampaignAnalyticsResponse(
        CampaignStatus status,
        Engagement engagement,
        @JsonInclude(JsonInclude.Include.NON_NULL) Results results) {

    public record Summary(long id, String name, CampaignStatus status) {
    }

    public record Engagement(long views, long likes, long comments, long shares) {
    }

    public record Results(long redemptions, long revenueCents, BigDecimal roiPercent,
                           boolean refunded) {
    }
}
