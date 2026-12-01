package com.flavors.campaign.controller;

import com.flavors.campaign.dto.AdminDisputeDetailResponse;
import com.flavors.campaign.dto.AdminDisputeSummaryResponse;
import com.flavors.campaign.dto.DisputeDecisionRequest;
import com.flavors.campaign.dto.DisputeResponse;
import com.flavors.campaign.service.DisputeService;
import com.flavors.dto.CurrentUser;
import jakarta.validation.Valid;
import java.util.List;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * UC-F8.1 for the admin (FR-F8.4, FR-F8.5). SecurityConfig lets only an admin who passed the second factor reach
 * {@code /api/admin/**} (the role {@code ROLE_ADMIN_MFA}), the same rule as every other admin endpoint.
 */
@RestController
@RequestMapping("/api/admin/disputes")
public class AdminDisputeController {

    private final DisputeService disputes;

    public AdminDisputeController(DisputeService disputes) {
        this.disputes = disputes;
    }

    @GetMapping
    List<AdminDisputeSummaryResponse> open() {
        return disputes.listOpen();
    }

    @GetMapping("/{disputeId}")
    AdminDisputeDetailResponse detail(@PathVariable long disputeId) {
        return disputes.detail(disputeId);
    }

    /** The creator's share, 0 to 100, once. The same decision again answers the same; a different one is a 409. */
    @PostMapping("/{disputeId}/decision")
    DisputeResponse decide(@AuthenticationPrincipal CurrentUser admin, @PathVariable long disputeId,
                           @Valid @RequestBody DisputeDecisionRequest request) {
        return disputes.decide(admin.getId(), disputeId, request.creatorSharePercent());
    }
}
