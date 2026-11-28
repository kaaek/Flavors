package com.flavors.campaign.api;

/** What the payment side needs to know about a locked campaign when it applies the provider's answer. */
public record CampaignPaymentState(long id, String name, Long brandId, Long creatorId, CampaignStatus status) {
}
