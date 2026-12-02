package com.flavors.campaign.dto;

import java.time.Instant;

/**
 * What a brand sees of a creator's profile warning (FR-F9.2): when it was issued. The campaign name stays out because
 * the campaign may belong to another brand.
 */
public record CreatorWarningResponse(Instant createdAt) {
}
