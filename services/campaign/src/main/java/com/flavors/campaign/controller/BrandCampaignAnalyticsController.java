package com.flavors.campaign.controller;

import com.flavors.campaign.dto.BrandCampaignAnalyticsResponse;
import com.flavors.campaign.dto.BrandCampaignAnalyticsResponse.Summary;
import com.flavors.campaign.service.BrandCampaignAnalyticsService;
import com.flavors.dto.CurrentUser;
import java.util.List;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The brand's campaign performance and ROI (UC-F13.1). Under {@code /api/brand/**}, so only the BRAND role gets in, and
 * the brand is always the logged-in user: another brand's campaign answers 404, like the rest of the brand campaign API.
 */
@RestController
@RequestMapping("/api/brand/campaigns")
public class BrandCampaignAnalyticsController {

    private final BrandCampaignAnalyticsService analytics;

    public BrandCampaignAnalyticsController(BrandCampaignAnalyticsService analytics) {
        this.analytics = analytics;
    }

    @GetMapping("/analytics")
    List<Summary> list(@AuthenticationPrincipal CurrentUser brand) {
        return analytics.list(brand.getId());
    }

    @GetMapping("/{campaignId}/analytics")
    BrandCampaignAnalyticsResponse get(@AuthenticationPrincipal CurrentUser brand, @PathVariable long campaignId) {
        return analytics.get(brand.getId(), campaignId);
    }
}
