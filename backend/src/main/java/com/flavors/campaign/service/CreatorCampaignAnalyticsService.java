package com.flavors.campaign.service;

import com.flavors.campaign.api.CampaignStatus;
import com.flavors.campaign.dto.CreatorCampaignAnalyticsResponse;
import com.flavors.campaign.dto.CreatorCampaignAnalyticsResponse.Engagement;
import com.flavors.campaign.dto.CreatorCampaignAnalyticsResponse.Results;
import com.flavors.campaign.dto.CreatorCampaignAnalyticsResponse.Summary;
import com.flavors.campaign.entity.Campaign;
import com.flavors.campaign.entity.Dispute;
import com.flavors.campaign.repository.CampaignRepository;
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

@Service
public class CreatorCampaignAnalyticsService {

    private static final String UNAVAILABLE = "Campaign analytics are temporarily unavailable.";

    private final CampaignRepository campaigns;
    private final DisputeRepository disputes;
    private final RestClient creators;
    private final RestClient offers;

    public CreatorCampaignAnalyticsService(CampaignRepository campaigns,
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

    public List<Summary> list(long creatorId) {
        return campaigns.findByCreatorIdAndStatusNotOrderByUpdatedAtDescIdDesc(creatorId, CampaignStatus.DRAFT)
                .stream().map(c -> new Summary(c.getId(), c.getName(), c.getStatus())).toList();
    }

    public CreatorCampaignAnalyticsResponse get(long creatorId, long campaignId) {
        Campaign campaign = campaigns.findByIdAndCreatorIdAndStatusNot(campaignId, creatorId, CampaignStatus.DRAFT)
                .orElseThrow(CampaignNotFoundException::new);
        var figures = read(creators, InternalCreatorsV1.Engagement.class, InternalCreatorsV1.ENGAGEMENT_PATH,
                creatorId, campaignId);
        Engagement engagement = new Engagement(figures.views(), figures.likes(), figures.comments(), figures.shares());
        return switch (campaign.getStatus()) {
            case REJECTED, DECLINED, CANCELLED -> new CreatorCampaignAnalyticsResponse(
                    campaign.getStatus(), engagement, null);
            default -> new CreatorCampaignAnalyticsResponse(campaign.getStatus(), engagement, results(campaign));
        };
    }

    private Results results(Campaign campaign) {
        var totals = read(offers, InternalOffersV1.RedemptionTotals.class, InternalOffersV1.REDEMPTION_TOTALS_PATH,
                campaign.getId());
        long agreedPrice = campaign.getAgreedPriceCents() == null ? 0 : campaign.getAgreedPriceCents();
        long refunded = refundedCents(campaign, agreedPrice);
        return new Results(totals.redemptions(), totals.revenueCents(), Roi.campaignPercent(
                totals.redemptions(), totals.revenueCents(), agreedPrice, refunded, totals.discountCents()),
                Roi.isFullyRefunded(agreedPrice, refunded));
    }

    /** What went back to the brand, from the money outcome and, for a split, the dispute's decided share. */
    private long refundedCents(Campaign campaign, long agreedPrice) {
        var outcome = campaign.getMoneyOutcome();
        Integer share = outcome != Campaign.MoneyOutcome.SPLIT ? null
                : disputes.findByCampaignId(campaign.getId()).map(Dispute::getCreatorSharePercent).orElse(null);
        return Roi.refundedCents(outcome == null ? null : outcome.name(), agreedPrice, share);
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
