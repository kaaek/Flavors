package com.flavors.payment.dto;

import com.flavors.campaign.api.CampaignStatus;

public record CreatorPaymentResponse(long campaignId, String name, String brandName, CampaignStatus campaignStatus,
                                     Long agreedPriceCents, boolean cancellationRefundRequested,
                                     boolean disputeDecided, EscrowResponse escrow) {}
