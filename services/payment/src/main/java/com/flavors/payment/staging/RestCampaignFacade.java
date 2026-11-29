package com.flavors.payment.staging;

import com.flavors.campaign.api.ActivationResult;
import com.flavors.campaign.api.CampaignFacade;
import com.flavors.campaign.api.CampaignPayability;
import com.flavors.campaign.api.CampaignPaymentState;
import com.flavors.campaign.api.CampaignStatus;
import com.flavors.campaign.api.CampaignUnavailableException;
import com.flavors.campaign.api.ProofCampaign;
import com.flavors.campaign.api.ReleaseAuthorizationState;
import com.flavors.contracts.internal.v1.InternalCampaignsV1;
import com.flavors.exception.CampaignNotFoundException;
import java.net.http.HttpClient;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

/** Uses campaign's existing internal API directly on the service network. */
@Service
public class RestCampaignFacade implements CampaignFacade {

    private final RestClient http;

    public RestCampaignFacade(@Value("${flavors.campaign.base-url}") String baseUrl,
                              @Value("${flavors.internal.key:}") String internalKey) {
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(client);
        factory.setReadTimeout(Duration.ofSeconds(10));
        http = RestClient.builder().requestFactory(factory).baseUrl(baseUrl)
                .defaultHeader(InternalCampaignsV1.KEY_HEADER, internalKey).build();
    }

    @Override
    public CampaignPayability payability(long brandId, long campaignId, Instant now) {
        var result = call(() -> http.get().uri("/internal/campaigns/{id}/payability?brandId={brandId}",
                        campaignId, brandId).retrieve().body(InternalCampaignsV1.Payability.class));
        return new CampaignPayability(result.payable(), CampaignStatus.valueOf(result.status()),
                result.agreedPriceCents(), result.paymentDeadline(), result.brandId(), result.creatorId(),
                result.name(), result.campaignVersion());
    }

    @Override
    public CampaignPaymentState paymentState(long campaignId) {
        ProofCampaign campaign = proofCampaign(campaignId);
        return new CampaignPaymentState(campaign.id(), campaign.name(), campaign.brandId(), campaign.creatorId(),
                campaign.status());
    }

    @Override
    public ActivationResult activate(long campaignId, long chargeTransactionId, long amountCents) {
        var result = call(() -> http.post().uri("/internal/campaigns/{id}/activation", campaignId)
                .body(new InternalCampaignsV1.Activation(chargeTransactionId, amountCents))
                .retrieve().body(InternalCampaignsV1.ActivationResult.class));
        return new ActivationResult(ActivationResult.Outcome.valueOf(result.outcome()), result.reason(),
                CampaignStatus.valueOf(result.status()), result.campaignVersion());
    }

    @Override
    public ReleaseAuthorizationState releaseAuthorization(long campaignId) {
        var result = call(() -> http.get().uri("/internal/campaigns/{id}/release-authorization", campaignId)
                .retrieve().body(InternalCampaignsV1.ReleaseAuthorization.class));
        return new ReleaseAuthorizationState(result.authorized(), result.source(), result.submissionId(),
                result.reviewId(), result.creatorId(), result.agreedPriceCents(), result.campaignVersion(),
                result.disputeId(), result.creatorSharePercent());
    }

    @Override
    public void requireOwnedByBrand(long brandId, long campaignId) {
        if (!Objects.equals(proofCampaign(campaignId).brandId(), brandId)) {
            throw new CampaignNotFoundException();
        }
    }

    @Override
    public void requireReceivedByCreator(long creatorId, long campaignId) {
        if (!proofCampaign(campaignId).visibleToCreator(creatorId)) {
            throw new CampaignNotFoundException();
        }
    }

    @Override
    public ProofCampaign proofCampaign(long campaignId) {
        var result = call(() -> http.get().uri("/internal/campaigns/{id}/proof-context", campaignId)
                .retrieve().body(InternalCampaignsV1.ProofContext.class));
        return new ProofCampaign(result.id(), result.name(), CampaignStatus.valueOf(result.status()),
                result.brandId(), result.creatorId(), result.currentProofRound(), result.proofReviewDeadline(),
                result.screenshotsRequired());
    }

    private static <T> T call(Supplier<T> request) {
        try {
            T result = request.get();
            if (result == null) {
                throw new CampaignUnavailableException("Campaign answered without a body.", null);
            }
            return result;
        } catch (RestClientResponseException e) {
            if (e.getStatusCode().isSameCodeAs(HttpStatus.NOT_FOUND)) {
                throw new CampaignNotFoundException();
            }
            throw new CampaignUnavailableException("Campaign answered HTTP " + e.getStatusCode().value(), e);
        } catch (RestClientException e) {
            throw new CampaignUnavailableException("Campaign could not be reached.", e);
        }
    }
}
