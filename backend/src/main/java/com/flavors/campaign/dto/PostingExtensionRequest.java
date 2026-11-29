package com.flavors.campaign.dto;

import jakarta.validation.constraints.NotNull;
import java.time.LocalDate;

/** The new last posting date the brand picks when no proof arrived by the old one (FR-F9.4). */
public record PostingExtensionRequest(@NotNull LocalDate lastPostingDate) {
}
