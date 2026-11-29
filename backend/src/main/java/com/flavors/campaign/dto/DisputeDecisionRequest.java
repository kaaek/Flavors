package com.flavors.campaign.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;

/** The admin's decision (FR-F8.5): the share of the payment that goes to the creator, 0 (full refund to the brand) to 100. */
public record DisputeDecisionRequest(
        @NotNull(message = "Choose the creator's share.")
        @Min(value = 0, message = "The creator's share is 0 to 100 percent.")
        @Max(value = 100, message = "The creator's share is 0 to 100 percent.")
        Integer creatorSharePercent) {
}
