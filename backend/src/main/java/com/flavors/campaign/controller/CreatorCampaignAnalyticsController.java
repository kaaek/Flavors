package com.flavors.campaign.controller;

import com.flavors.campaign.dto.CreatorCampaignAnalyticsResponse;
import com.flavors.campaign.dto.CreatorCampaignAnalyticsResponse.Summary;
import com.flavors.campaign.service.CreatorCampaignAnalyticsService;
import com.flavors.dto.CurrentUser;
import java.util.List;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/creator/campaigns")
public class CreatorCampaignAnalyticsController {

    private final CreatorCampaignAnalyticsService analytics;

    public CreatorCampaignAnalyticsController(CreatorCampaignAnalyticsService analytics) {
        this.analytics = analytics;
    }

    @GetMapping("/analytics")
    List<Summary> list(@AuthenticationPrincipal CurrentUser creator) {
        return analytics.list(creator.getId());
    }

    @GetMapping("/{campaignId}/analytics")
    CreatorCampaignAnalyticsResponse get(@AuthenticationPrincipal CurrentUser creator, @PathVariable long campaignId) {
        return analytics.get(creator.getId(), campaignId);
    }
}
