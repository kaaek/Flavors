package com.flavors.campaign.controller;

import com.flavors.campaign.dto.DisputeEvidenceRequest;
import com.flavors.campaign.dto.DisputeResponse;
import com.flavors.campaign.service.DisputeService;
import com.flavors.campaign.service.DisputeService.Side;
import com.flavors.dto.CurrentUser;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * UC-F8.1: the two sides read their dispute and add evidence (FR-F8.3). Role prefixes are enforced by SecurityConfig;
 * ownership is checked by the service (another party's campaign is a 404).
 */
@RestController
public class DisputeController {

    private final DisputeService disputes;

    public DisputeController(DisputeService disputes) {
        this.disputes = disputes;
    }

    @GetMapping("/api/brand/campaigns/{campaignId}/dispute")
    DisputeResponse brandView(@AuthenticationPrincipal CurrentUser user, @PathVariable long campaignId) {
        return disputes.view(Side.BRAND, user.getId(), campaignId);
    }

    @GetMapping("/api/creator/campaigns/{campaignId}/dispute")
    DisputeResponse creatorView(@AuthenticationPrincipal CurrentUser user, @PathVariable long campaignId) {
        return disputes.view(Side.CREATOR, user.getId(), campaignId);
    }

    @PostMapping("/api/brand/campaigns/{campaignId}/dispute/evidence")
    DisputeResponse brandAddsEvidence(@AuthenticationPrincipal CurrentUser user, @PathVariable long campaignId,
                                      @RequestBody DisputeEvidenceRequest request) {
        return disputes.addEvidence(Side.BRAND, user.getId(), campaignId, request);
    }

    @PostMapping("/api/creator/campaigns/{campaignId}/dispute/evidence")
    DisputeResponse creatorAddsEvidence(@AuthenticationPrincipal CurrentUser user, @PathVariable long campaignId,
                                        @RequestBody DisputeEvidenceRequest request) {
        return disputes.addEvidence(Side.CREATOR, user.getId(), campaignId, request);
    }
}
