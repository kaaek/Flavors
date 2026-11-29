package com.flavors.campaign.dto;

import java.time.Instant;

/** A warning on the caller's profile after cancelling an accepted campaign (FR-F9.2). */
public record ProfileWarningResponse(long campaignId, String reason, Instant createdAt) {
}
