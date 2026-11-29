package com.flavors.mapper;

import com.flavors.dto.PortfolioResponse;
import com.flavors.repository.PortfolioReadRepository.CompletedCampaign;
import com.flavors.entity.CreatorProfile;
import com.flavors.entity.SocialAccount;
import java.util.List;
import java.util.Set;
import org.springframework.stereotype.Component;

/** Converts a creator's profile, accounts and campaigns into the Manage Portfolio response. */
@Component
public class PortfolioMapper {

    public PortfolioResponse toResponse(CreatorProfile profile, List<SocialAccount> accounts,
                                        List<CompletedCampaign> completedCampaigns, Set<Long> featuredCampaignIds) {
        return new PortfolioResponse(
                profile.getDisplayName(),
                profile.getBio(),
                profile.getFoodCategory(),
                profile.getLocation(),
                profile.getPriceMinCents(),
                profile.getPriceMaxCents(),
                accounts.stream()
                        .map(a -> new PortfolioResponse.SocialAccountView(
                                a.getPlatform(), a.getStatus(), a.getFollowers(), a.getEngagementRate(), a.getLastPulledAt()))
                        .toList(),
                completedCampaigns.stream()
                        .map(c -> new PortfolioResponse.CampaignView(c.id(), c.name(), featuredCampaignIds.contains(c.id())))
                        .toList());
    }
}