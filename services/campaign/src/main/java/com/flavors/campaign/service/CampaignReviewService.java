package com.flavors.campaign.service;

import com.flavors.campaign.entity.Review;

public interface CampaignReviewService {
    Review submit(long brandId, long campaignId, short rating, String text);
    Review get(long brandId, long campaignId);
}
