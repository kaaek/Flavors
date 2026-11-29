package com.flavors.campaign.dto;

import java.time.LocalDate;

/** The posting date after the one allowed extension. */
public record PostingExtensionResponse(long campaignId, LocalDate lastPostingDate, boolean postingExtensionUsed) {
}
