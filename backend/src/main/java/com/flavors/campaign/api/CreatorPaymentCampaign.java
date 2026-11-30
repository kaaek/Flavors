package com.flavors.campaign.api;

/** Creator-visible campaign context for payment reads. No payment state or dispute evidence crosses this boundary. */
public record CreatorPaymentCampaign(long campaignId, String name, String brandName, CampaignStatus campaignStatus,
                                     Long agreedPriceCents, boolean cancellationRefundRequested,
                                     boolean disputeDecided) {}
