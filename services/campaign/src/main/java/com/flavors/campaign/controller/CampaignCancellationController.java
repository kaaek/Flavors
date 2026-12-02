package com.flavors.campaign.controller;

import com.flavors.campaign.dto.CancelCampaignResponse;
import com.flavors.campaign.dto.CancellationOptionsResponse;
import com.flavors.campaign.dto.PostingExtensionRequest;
import com.flavors.campaign.dto.PostingExtensionResponse;
import com.flavors.campaign.dto.CreatorWarningResponse;
import com.flavors.campaign.dto.ProfileWarningResponse;
import com.flavors.campaign.service.CampaignCancellationService;
import com.flavors.campaign.service.CampaignCancellationService.Side;
import com.flavors.dto.CurrentUser;
import jakarta.validation.Valid;
import java.util.List;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/**
 * UC-F9.1: the brand or the creator cancels a campaign; the brand moves its last posting date once. Role prefixes are
 * enforced by SecurityConfig; ownership is checked by the service (another party's campaign is a 404).
 */
@RestController
public class CampaignCancellationController {

    private final CampaignCancellationService cancellations;

    public CampaignCancellationController(CampaignCancellationService cancellations) {
        this.cancellations = cancellations;
    }

    /** Send a new Idempotency-Key for each click; a retry with the same key gets the same answer. */
    @PostMapping("/api/brand/campaigns/{campaignId}/cancel")
    CancelCampaignResponse brandCancels(@AuthenticationPrincipal CurrentUser user, @PathVariable long campaignId,
                                        @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        return cancellations.cancel(Side.BRAND, user.getId(), campaignId, key);
    }

    @PostMapping("/api/creator/campaigns/{campaignId}/cancel")
    CancelCampaignResponse creatorCancels(@AuthenticationPrincipal CurrentUser user, @PathVariable long campaignId,
                                          @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        return cancellations.cancel(Side.CREATOR, user.getId(), campaignId, key);
    }

    @GetMapping("/api/brand/campaigns/{campaignId}/cancellation")
    CancellationOptionsResponse brandOptions(@AuthenticationPrincipal CurrentUser user, @PathVariable long campaignId) {
        return cancellations.options(Side.BRAND, user.getId(), campaignId);
    }

    @GetMapping("/api/creator/campaigns/{campaignId}/cancellation")
    CancellationOptionsResponse creatorOptions(@AuthenticationPrincipal CurrentUser user,
                                               @PathVariable long campaignId) {
        return cancellations.options(Side.CREATOR, user.getId(), campaignId);
    }

    /** FR-F9.4: no proof by the last posting date, so the brand moves the date, once. */
    @PostMapping("/api/brand/campaigns/{campaignId}/posting-extension")
    PostingExtensionResponse extendPostingDate(@AuthenticationPrincipal CurrentUser user,
                                               @PathVariable long campaignId,
                                               @Valid @RequestBody PostingExtensionRequest request) {
        return cancellations.extendPostingDate(user.getId(), campaignId, request.lastPostingDate());
    }

    /** FR-F9.2: the warnings on the caller's own profile. */
    @GetMapping({"/api/brand/warnings", "/api/creator/warnings"})
    List<ProfileWarningResponse> warnings(@AuthenticationPrincipal CurrentUser user) {
        return cancellations.warnings(user.getId());
    }

    /** FR-F9.2: a brand looking at a creator's profile sees the creator's warnings. */
    @GetMapping("/api/brand/creators/{creatorId}/warnings")
    List<CreatorWarningResponse> creatorWarnings(@PathVariable long creatorId) {
        return cancellations.creatorWarnings(creatorId);
    }
}
