package com.flavors.service.impl;

import com.flavors.campaign.api.CampaignStatus;
import com.flavors.dto.OfferSuggestionResponse;
import com.flavors.exception.CampaignNotFoundException;
import com.flavors.platform.web.ProblemException;
import com.flavors.repository.OfferCampaignRepository;
import com.flavors.repository.OfferSuggestionRepository;
import java.time.Clock;
import java.util.Optional;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@Transactional(readOnly = true)
public class OfferSuggestionService {

    private static final Pattern EDGE_WHITESPACE = Pattern.compile("(?U)\\A\\s+|(?<!\\s)\\s+\\z");
    private static final int MAX_LENGTH = 1_000;

    private final OfferCampaignRepository campaigns;
    private final OfferSuggestionRepository suggestions;
    private final Clock clock;

    public OfferSuggestionService(OfferCampaignRepository campaigns, OfferSuggestionRepository suggestions, Clock clock) {
        this.campaigns = campaigns;
        this.suggestions = suggestions;
        this.clock = clock;
    }

    public Optional<OfferSuggestionResponse> getForCreator(long creatorId, long campaignId) {
        var campaign = campaigns.findByIdAndCreatorId(campaignId, creatorId)
                .filter(row -> row.getStatus() != CampaignStatus.DRAFT)
                .orElseThrow(CampaignNotFoundException::new);
        return suggestions.find(campaignId, campaign.getCreatorId());
    }

    public Optional<OfferSuggestionResponse> getForBrand(long brandId, long campaignId) {
        var campaign = campaigns.findByIdAndBrandId(campaignId, brandId)
                .orElseThrow(CampaignNotFoundException::new);
        return suggestions.find(campaignId, campaign.getCreatorId());
    }

    @Transactional
    public OfferSuggestionResponse save(long creatorId, long campaignId, String text) {
        // Acquire the campaign lock first, as the brand's offer save does, and check status under that lock.
        var campaign = campaigns.findByIdAndCreatorIdForUpdate(campaignId, creatorId)
                .filter(row -> row.getStatus() != CampaignStatus.DRAFT)
                .orElseThrow(CampaignNotFoundException::new);
        if (!OfferServiceImpl.EDITABLE.contains(campaign.getStatus())) {
            throw new ProblemException(HttpStatus.CONFLICT, "Offer suggestions cannot be edited in this campaign status.");
        }
        String trimmed = text == null ? "" : EDGE_WHITESPACE.matcher(text).replaceAll("");
        if (trimmed.isEmpty()) {
            throw new ProblemException(HttpStatus.BAD_REQUEST, "Enter an offer suggestion.");
        }
        if (trimmed.codePointCount(0, trimmed.length()) > MAX_LENGTH || trimmed.indexOf(0) >= 0) {
            throw new ProblemException(HttpStatus.BAD_REQUEST, "Enter valid text of up to 1,000 characters.");
        }
        return suggestions.save(campaignId, creatorId, trimmed, clock.instant());
    }
}
