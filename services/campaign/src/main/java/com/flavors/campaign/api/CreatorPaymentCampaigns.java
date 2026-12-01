package com.flavors.campaign.api;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;

/** Campaign-owned metadata and visibility for the payment view while campaign and payment share a runtime. */
public interface CreatorPaymentCampaigns {
    Page<CreatorPaymentCampaign> page(long creatorId, Pageable pageable);

    CreatorPaymentCampaign get(long creatorId, long campaignId);
}
