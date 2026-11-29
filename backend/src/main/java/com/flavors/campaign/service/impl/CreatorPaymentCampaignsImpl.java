package com.flavors.campaign.service.impl;

import com.flavors.campaign.api.CreatorPaymentCampaign;
import com.flavors.campaign.api.CreatorPaymentCampaigns;
import com.flavors.campaign.repository.CampaignRepository;
import com.flavors.exception.CampaignNotFoundException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@Transactional(readOnly = true)
public class CreatorPaymentCampaignsImpl implements CreatorPaymentCampaigns {
    private final CampaignRepository campaigns;

    public CreatorPaymentCampaignsImpl(CampaignRepository campaigns) {
        this.campaigns = campaigns;
    }

    @Override
    public Page<CreatorPaymentCampaign> page(long creatorId, Pageable pageable) {
        return campaigns.findCreatorPaymentCampaigns(creatorId, pageable);
    }

    @Override
    public CreatorPaymentCampaign get(long creatorId, long campaignId) {
        return campaigns.findCreatorPaymentCampaign(creatorId, campaignId).orElseThrow(CampaignNotFoundException::new);
    }
}
