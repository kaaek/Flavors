package com.flavors.campaign.service;

import com.flavors.campaign.api.CampaignStatus;
import com.flavors.campaign.dto.BrandCampaignAnalyticsResponse;
import com.flavors.campaign.dto.BrandCampaignAnalyticsResponse.Branch;
import com.flavors.campaign.dto.BrandCampaignAnalyticsResponse.Creator;
import com.flavors.campaign.dto.BrandCampaignAnalyticsResponse.Engagement;
import com.flavors.campaign.dto.BrandCampaignAnalyticsResponse.Redemption;
import com.flavors.campaign.dto.BrandCampaignAnalyticsResponse.Results;
import com.flavors.campaign.dto.BrandCampaignAnalyticsResponse.Summary;
import com.flavors.campaign.entity.Campaign.MoneyOutcome;
import com.flavors.campaign.entity.Dispute;
import com.flavors.campaign.enums.CancellationOutcome;
import com.flavors.campaign.enums.DisputeStatus;
import com.flavors.campaign.repository.CampaignRepository;
import com.flavors.campaign.repository.CampaignRepository.BrandAnalyticsFacts;
import com.flavors.campaign.repository.DisputeRepository;
import com.flavors.contracts.internal.v1.InternalCreatorsV1;
import com.flavors.contracts.internal.v1.InternalOffersV1;
import com.flavors.exception.CampaignNotFoundException;
import com.flavors.platform.analytics.Roi;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.server.ResponseStatusException;

/**
 * The brand's campaign performance and ROI (UC-F13.1, EEC-51). Like the creator's view (EEC-52), it composes the
 * figures on every request from the offer and creator internal APIs and never caches them, so a redemption shows at the
 * page's next refresh (FR-F13.5). The campaign-level figures use the same redemption totals and the same shared
 * {@code Roi} as the creator's view (EEC-52), so both sides see the same numbers. All cost arithmetic lives in
 * {@code Roi}: the adjusted cost after a refund, the cost per redemption and each branch's cost.
 */
@Service
public class BrandCampaignAnalyticsService {

    private static final String UNAVAILABLE = "Campaign analytics are temporarily unavailable.";

    private final CampaignRepository campaigns;
    private final DisputeRepository disputes;
    private final RestClient creators;
    private final RestClient offers;

    public BrandCampaignAnalyticsService(CampaignRepository campaigns,
                                         DisputeRepository disputes,
                                         @Value("${flavors.creator.base-url}") String creatorUrl,
                                         @Value("${flavors.offer.base-url}") String offerUrl,
                                         @Value("${flavors.internal.key:}") String key) {
        this.campaigns = campaigns;
        this.disputes = disputes;
        var factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(3)).build());
        factory.setReadTimeout(Duration.ofSeconds(5));
        this.creators = RestClient.builder().requestFactory(factory).baseUrl(creatorUrl)
                .defaultHeader(InternalCreatorsV1.KEY_HEADER, key).build();
        this.offers = RestClient.builder().requestFactory(factory).baseUrl(offerUrl)
                .defaultHeader(InternalOffersV1.KEY_HEADER, key).build();
    }

    /** All the brand's campaigns except drafts, most recently changed first, each marked past or not (FR-F13.7). */
    public List<Summary> list(long brandId) {
        return campaigns.findBrandAnalyticsCampaigns(brandId).stream()
                .map(c -> new Summary(c.getId(), c.getName(), c.getStatus(), c.getCreatorName(),
                        isPast(c.getStatus(), c.getMoneyOutcome(), c.getDisputeStatus(), c.getCancellationOutcome()),
                        c.getUpdatedAt()))
                .toList();
    }

    public BrandCampaignAnalyticsResponse get(long brandId, long campaignId) {
        BrandAnalyticsFacts campaign = campaigns.findBrandAnalyticsCampaign(brandId, campaignId)
                .orElseThrow(CampaignNotFoundException::new);
        // Not agreed yet (or never): nothing is owed to the creator, so the cost is the discounts alone.
        long agreedPrice = campaign.getAgreedPriceCents() == null ? 0 : campaign.getAgreedPriceCents();
        // A refund or a dispute split lowers what the brand paid. A frozen campaign has no money outcome yet, so it
        // keeps its normal cost until the dispute is settled.
        long refunded = refundedCents(campaign.getId(), campaign.getMoneyOutcome(), agreedPrice);
        boolean fullyRefunded = Roi.isFullyRefunded(agreedPrice, refunded);
        var totals = read(offers, InternalOffersV1.RedemptionTotals.class, InternalOffersV1.REDEMPTION_TOTALS_PATH,
                campaignId);
        var details = read(offers, InternalOffersV1.RedemptionDetails.class,
                InternalOffersV1.REDEMPTION_DETAILS_PATH, campaignId);

        long cost = Roi.cost(agreedPrice, refunded, totals.discountCents());
        Results results = new Results(totals.redemptions(), totals.revenueCents(), totals.discountCents(), cost,
                Roi.costPerRedemptionCents(cost, totals.redemptions()),
                Roi.campaignPercent(totals.redemptions(), totals.revenueCents(), agreedPrice, refunded,
                        totals.discountCents()),
                details.qrCodesIssued(), fullyRefunded);
        Creator creator = campaign.getCreatorId() == null ? null
                : new Creator(campaign.getCreatorId(), campaign.getCreatorName());
        return new BrandCampaignAnalyticsResponse(campaign.getId(), campaign.getName(), campaign.getStatus(), creator,
                campaign.getAgreedPriceCents(), engagement(campaign.getCreatorId(), campaignId), results,
                branches(details.branches(), agreedPrice - refunded, fullyRefunded), recent(details.recent()));
    }

    /** What went back to the brand, from the money outcome and, for a split, the dispute's decided share (as EEC-52). */
    private long refundedCents(long campaignId, MoneyOutcome outcome, long agreedPrice) {
        Integer share = outcome != MoneyOutcome.SPLIT ? null
                : disputes.findByCampaignId(campaignId).map(Dispute::getCreatorSharePercent).orElse(null);
        return Roi.refundedCents(outcome == null ? null : outcome.name(), agreedPrice, share);
    }

    /**
     * FR-F13.7: a campaign is past once its money is settled or it can no longer run: the payment was released
     * (COMPLETED) or refunded, the dispute was decided, or the campaign was cancelled, expired, rejected, declined or
     * removed. A campaign with an open dispute is never past: its payment is still frozen.
     */
    static boolean isPast(CampaignStatus status, MoneyOutcome moneyOutcome, DisputeStatus dispute,
                          CancellationOutcome cancellation) {
        if (dispute == DisputeStatus.OPEN) {
            return false;
        }
        if (moneyOutcome != null || dispute == DisputeStatus.DECIDED
                || cancellation == CancellationOutcome.FULL_REFUND) {
            return true;
        }
        return switch (status) {
            case COMPLETED, CANCELLED, EXPIRED, REJECTED, DECLINED, REMOVED -> true;
            default -> false;
        };
    }

    private Engagement engagement(Long creatorId, long campaignId) {
        if (creatorId == null) {
            return new Engagement(0, 0, 0, 0, null, false);
        }
        var figures = read(creators, InternalCreatorsV1.Engagement.class, InternalCreatorsV1.ENGAGEMENT_PATH,
                creatorId, campaignId);
        // EX-F13.1.3: a disconnected account keeps its last figures; the page shows when they were pulled.
        var freshness = read(creators, InternalCreatorsV1.EngagementFreshness.class,
                InternalCreatorsV1.ENGAGEMENT_FRESHNESS_PATH, creatorId, campaignId);
        return new Engagement(figures.views(), figures.likes(), figures.comments(), figures.shares(),
                freshness.lastUpdatedAt(), freshness.accountConnected());
    }

    /**
     * Each branch carries its own discounts and a share of the price paid (agreed - refunded). Like the campaign, a
     * branch has no ROI without a redemption or when the whole price was refunded.
     */
    private static List<Branch> branches(List<InternalOffersV1.BranchTotal> totals, long paidPrice,
                                         boolean fullyRefunded) {
        if (totals == null) {
            return List.of();
        }
        long redemptions = totals.stream().mapToLong(InternalOffersV1.BranchTotal::redemptions).sum();
        return totals.stream().map(branch -> {
            long cost = Roi.branchCostCents(paidPrice, branch.redemptions(), redemptions, branch.discountCents());
            return new Branch(branch.branchId(), branch.branchName(), branch.redemptions(), branch.revenueCents(),
                    branch.discountCents(), cost, Roi.costPerRedemptionCents(cost, branch.redemptions()),
                    branch.redemptions() == 0 || fullyRefunded ? null : Roi.percent(branch.revenueCents(), cost));
        }).toList();
    }

    private static List<Redemption> recent(List<InternalOffersV1.RedemptionRow> rows) {
        if (rows == null) {
            return List.of();
        }
        return rows.stream().map(row -> new Redemption(row.redeemedAt(), row.branchName(), row.billCents(),
                row.discountCents(), row.maskedPhone())).toList();
    }

    private static <T> T read(RestClient client, Class<T> type, String path, Object... variables) {
        try {
            T body = client.get().uri(path, variables).retrieve().body(type);
            if (body != null) {
                return body;
            }
        } catch (RestClientException e) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, UNAVAILABLE, e);
        }
        throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, UNAVAILABLE);
    }
}
