package com.flavors.dto;

import java.time.Instant;

public record OfferSuggestionResponse(long campaignId, long creatorId, String text, Instant createdAt, Instant updatedAt) {
}
