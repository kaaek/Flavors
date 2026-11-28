package com.flavors.campaign.api;

/** A campaign the brand may pay for right now, locked for the payment transaction. */
public record PayableCampaign(long id, Long agreedPriceCents) {
}
