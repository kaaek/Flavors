package com.flavors.service.impl;

import static java.util.stream.Collectors.toMap;

import com.flavors.dto.CreatorPortfolioResponse;
import com.flavors.repository.PortfolioReadRepository.CompletedCampaign;
import com.flavors.entity.CreatorProfile;
import com.flavors.entity.PortfolioFeature;
import com.flavors.repository.PortfolioReadRepository.CampaignReview;
import com.flavors.enums.VerificationStatus;
import com.flavors.exception.CreatorNotFoundException;
import com.flavors.mapper.CreatorPortfolioMapper;
import com.flavors.repository.PortfolioReadRepository;
import com.flavors.repository.CreatorProfileRepository;
import com.flavors.repository.PortfolioFeatureRepository;
import com.flavors.repository.PortfolioReadRepository.CampaignTotals;
import com.flavors.repository.SocialAccountRepository;
import com.flavors.service.PortfolioViewService;
import com.flavors.platform.analytics.Roi;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@Transactional(readOnly = true)
class PortfolioViewServiceImpl implements PortfolioViewService {

    private final CreatorProfileRepository profiles;
    private final SocialAccountRepository socialAccounts;
    private final PortfolioReadRepository reads;
    private final PortfolioFeatureRepository features;
    private final CreatorPortfolioMapper mapper;

    PortfolioViewServiceImpl(CreatorProfileRepository profiles, SocialAccountRepository socialAccounts,
                             PortfolioReadRepository reads, PortfolioFeatureRepository features,
                             CreatorPortfolioMapper mapper) {
        this.profiles = profiles;
        this.socialAccounts = socialAccounts;
        this.reads = reads;
        this.features = features;
        this.mapper = mapper;
    }

    @Override
    public CreatorPortfolioResponse view(long creatorId) {
        // A creator who waits for approval has no portfolio, and a brand cannot tell her from one who does not exist.
        CreatorProfile profile = profiles.findById(creatorId)
                .filter(p -> p.getVerificationStatus() == VerificationStatus.APPROVED)
                .orElseThrow(() -> new CreatorNotFoundException(creatorId));

        List<CampaignReview> creatorReviews = reads.reviewsForCreator(creatorId);
        return mapper.toResponse(
                profile,
                socialAccounts.findByCreatorId(creatorId),
                featuredCampaigns(creatorId),
                creatorReviews,
                averageRating(creatorReviews));
    }

    /** Her featured campaigns, newest first, each with its redemptions and ROI. */
    private List<CreatorPortfolioResponse.FeaturedCampaignView> featuredCampaigns(long creatorId) {
        List<Long> featuredIds = features.findByCreatorId(creatorId).stream()
                .map(PortfolioFeature::getCampaignId)
                .toList();
        if (featuredIds.isEmpty()) {
            return List.of();
        }

        List<CompletedCampaign> completed = reads.completedCampaignsById(featuredIds);
        if (completed.isEmpty()) {
            return List.of();
        }

        Map<Long, CampaignTotals> totals = reads
                .totalsByCampaign(completed.stream().map(CompletedCampaign::id).toList()).stream()
                .collect(toMap(CampaignTotals::campaignId, t -> t));

        return completed.stream().map(campaign -> {
            CampaignTotals t = totals.get(campaign.id());
            long count = t == null ? 0 : t.redemptions();
            // FR-F1.3 / EX-F1.1.1: verified only if completed AND at least one tracked redemption.
            boolean verified = count > 0;
            BigDecimal roi = null;
            if (verified) {
                long agreedPrice = campaign.agreedPriceCents() == null ? 0 : campaign.agreedPriceCents();
                long refunded = Roi.refundedCents(campaign.moneyOutcome(), agreedPrice, campaign.creatorSharePercent());
                roi = Roi.campaignPercent(count, t.revenueCents(), agreedPrice, refunded, t.discountCents());
            }
            return mapper.toFeatured(campaign, count, verified, roi);
        }).toList();
    }

    private static BigDecimal averageRating(List<CampaignReview> creatorReviews) {
        if (creatorReviews.isEmpty()) {
            return null;
        }
        double average = creatorReviews.stream().mapToInt(CampaignReview::rating).average().orElse(0);
        return BigDecimal.valueOf(average).setScale(1, RoundingMode.HALF_UP);
    }
}
