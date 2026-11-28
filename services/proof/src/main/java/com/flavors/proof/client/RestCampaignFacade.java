package com.flavors.proof.client;

import com.flavors.campaign.api.CampaignFacade;
import com.flavors.campaign.api.CampaignStatus;
import com.flavors.campaign.api.CampaignUnavailableException;
import com.flavors.campaign.api.ProofCampaign;
import com.flavors.contracts.internal.v1.InternalCampaignsV1;
import com.flavors.exception.DeliveryProofConflictException;
import com.flavors.exception.DeliveryProofNotFoundException;
import java.net.http.HttpClient;
import java.time.Duration;
import java.time.Instant;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

/**
 * Calls campaign's internal API ({@link InternalCampaignsV1}) over the cluster or compose network, never through the
 * gateway. {@code FLAVORS_CAMPAIGN_URL} and {@code FLAVORS_INTERNAL_KEY} come from the environment.
 *
 * <p>Answers: 404 becomes {@link DeliveryProofNotFoundException}, 409 {@link DeliveryProofConflictException} (campaign
 * refused, nothing changed), anything else (timeout, refused connection, 5xx) {@link CampaignUnavailableException},
 * where the outcome of a write is unknown.
 */
@Service
public class RestCampaignFacade implements CampaignFacade {

    private final RestClient http;

    public RestCampaignFacade(@Value("${flavors.campaign.base-url}") String baseUrl,
                              @Value("${flavors.internal.key:}") String internalKey) {
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(client);
        factory.setReadTimeout(Duration.ofSeconds(10));
        this.http = RestClient.builder().requestFactory(factory).baseUrl(baseUrl)
                .defaultHeader(InternalCampaignsV1.KEY_HEADER, internalKey).build();
    }

    @Override
    public ProofCampaign proofCampaignForCreator(long creatorId, long campaignId) {
        ProofCampaign campaign = proofCampaign(campaignId);
        if (!campaign.visibleToCreator(creatorId)) {
            throw new DeliveryProofNotFoundException();
        }
        return campaign;
    }

    @Override
    public ProofCampaign proofCampaignForBrand(long brandId, long campaignId) {
        ProofCampaign campaign = proofCampaign(campaignId);
        if (campaign.brandId() == null || campaign.brandId() != brandId) {
            throw new DeliveryProofNotFoundException();
        }
        return campaign;
    }

    @Override
    public ProofCampaign proofCampaign(long campaignId) {
        return call(() -> http.get().uri("/internal/campaigns/{id}/proof-context", campaignId).retrieve()
                .body(InternalCampaignsV1.ProofContext.class));
    }

    @Override
    public ProofCampaign acceptProofSubmission(long campaignId, int round, Instant submittedAt,
                                               Instant reviewDeadline) {
        return call(() -> http.post().uri("/internal/campaigns/{id}/proof-submitted", campaignId)
                // Campaign's answer is state based (a round it already accepted answers 200), the key names the call.
                .header(InternalCampaignsV1.IDEMPOTENCY_HEADER, InternalCampaignsV1.proofSubmittedKey(campaignId, round))
                .body(new InternalCampaignsV1.ProofSubmitted(round, submittedAt, reviewDeadline))
                .retrieve().body(InternalCampaignsV1.ProofContext.class));
    }

    private static ProofCampaign call(java.util.function.Supplier<InternalCampaignsV1.ProofContext> request) {
        try {
            InternalCampaignsV1.ProofContext context = request.get();
            if (context == null) {
                throw new CampaignUnavailableException("Campaign answered without a body", null);
            }
            return new ProofCampaign(context.id(), context.name(), CampaignStatus.valueOf(context.status()),
                    context.brandId(), context.creatorId(), context.currentProofRound(),
                    context.proofReviewDeadline(), context.screenshotsRequired());
        } catch (RestClientResponseException e) {
            if (e.getStatusCode().isSameCodeAs(HttpStatus.NOT_FOUND)) {
                throw new DeliveryProofNotFoundException();
            }
            if (e.getStatusCode().isSameCodeAs(HttpStatus.CONFLICT)) {
                throw new DeliveryProofConflictException(detailOf(e));
            }
            throw new CampaignUnavailableException("Campaign refused the request: HTTP " + e.getStatusCode().value(), e);
        } catch (RestClientException e) {
            throw new CampaignUnavailableException("Campaign could not be reached", e);
        }
    }

    private static String detailOf(RestClientResponseException e) {
        try {
            ProblemDetail problem = e.getResponseBodyAs(ProblemDetail.class);
            if (problem != null && problem.getDetail() != null) {
                return problem.getDetail();
            }
        } catch (RuntimeException ignored) {
            // fall through to the generic message
        }
        return "The campaign no longer accepts this proof.";
    }
}
