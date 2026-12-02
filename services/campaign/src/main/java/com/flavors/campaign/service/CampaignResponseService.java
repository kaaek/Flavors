package com.flavors.campaign.service;

import com.flavors.campaign.dto.CounterOfferRequest;
import com.flavors.campaign.dto.CounterOfferResponse;

public interface CampaignResponseService {

    void acceptCampaign(Long creatorId, Long campaignId);

    void rejectCampaign(Long creatorId, Long campaignId);

    void submitCounterOffer(
            Long creatorId,
            Long campaignId,
            CounterOfferRequest request);

    CounterOfferResponse getCounterOfferForCreator(
            Long creatorId, Long campaignId);

    CounterOfferResponse getCounterOfferForBrand(
            Long brandId, Long campaignId);

    void approveCounterOffer(Long brandId, Long campaignId);

    void declineCounterOffer(Long brandId, Long campaignId);

    void confirmCounterOffer(Long creatorId, Long campaignId);

    void refuseCounterOffer(Long creatorId, Long campaignId);

    int expireOverdueCampaignResponses();
}