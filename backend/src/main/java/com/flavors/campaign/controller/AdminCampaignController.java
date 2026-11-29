package com.flavors.campaign.controller;

import com.flavors.campaign.service.AdminCampaignService;
import com.flavors.campaign.service.AdminCampaignService.CampaignView;
import com.flavors.dto.CurrentUser;

import org.springframework.data.domain.Page;

import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/admin/campaigns")
@PreAuthorize("hasAuthority('ROLE_ADMIN_MFA')")
public class AdminCampaignController {

    private final AdminCampaignService campaigns;

    public AdminCampaignController(AdminCampaignService campaigns) {
        this.campaigns = campaigns;
    }

    public record RemovalRequest(String reason) {}

    @GetMapping
    public Page<CampaignView> list(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {

        return campaigns.list(page, size);
    }

    @GetMapping("/{id}")
    public CampaignView get(@PathVariable long id) {
        return campaigns.get(id);
    }

    @PostMapping("/{id}/removal")
    public CampaignView remove(
            @AuthenticationPrincipal CurrentUser user,
            @PathVariable long id,
            @RequestBody RemovalRequest request) {

        return campaigns.remove(
                id,
                user.getId(),
                request.reason()
        );
    }
}