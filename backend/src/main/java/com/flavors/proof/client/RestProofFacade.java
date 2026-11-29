package com.flavors.proof.client;

import com.flavors.contracts.internal.v1.InternalProofV1;
import com.flavors.proof.api.ProofFacade;
import com.flavors.proof.api.ProofUnavailableException;
import com.flavors.proof.api.SubmissionRef;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

/**
 * Campaign's view of the proof service: calls its internal API ({@link InternalProofV1}) over the cluster or compose
 * network, never through the gateway. {@code FLAVORS_PROOF_URL} and {@code FLAVORS_INTERNAL_KEY} come from the
 * environment. Both calls are reads: a failure is reported as {@link com.flavors.proof.api.ProofUnavailableException} (HTTP 503) and nothing
 * is half done.
 */
@Service
public class RestProofFacade implements ProofFacade {

    private final RestClient http;

    public RestProofFacade(@Value("${flavors.proof.base-url}") String baseUrl,
                           @Value("${flavors.internal.key:}") String internalKey) {
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(client);
        factory.setReadTimeout(Duration.ofSeconds(10));
        this.http = RestClient.builder().requestFactory(factory).baseUrl(baseUrl)
                .defaultHeader(InternalProofV1.KEY_HEADER, internalKey).build();
    }

    @Override
    public Optional<SubmissionRef> findSubmitted(long campaignId, long submissionId) {
        return fetch("/internal/proof/campaigns/{campaignId}/submissions/{submissionId}", campaignId, submissionId);
    }

    @Override
    public Optional<SubmissionRef> latestSubmitted(long campaignId) {
        return fetch("/internal/proof/campaigns/{campaignId}/submissions/latest", campaignId);
    }

    private Optional<SubmissionRef> fetch(String uri, Object... variables) {
        try {
            InternalProofV1.Submission found = http.get().uri(uri, variables).retrieve()
                    .body(InternalProofV1.Submission.class);
            return Optional.ofNullable(found)
                    .map(s -> new SubmissionRef(s.id(), s.campaignId(), s.round()));
        } catch (RestClientResponseException e) {
            if (e.getStatusCode().isSameCodeAs(HttpStatus.NOT_FOUND)) {
                return Optional.empty();
            }
            throw new ProofUnavailableException("The proof service refused the request: HTTP "
                    + e.getStatusCode().value(), e);
        } catch (RestClientException e) {
            throw new ProofUnavailableException("The proof service could not be reached", e);
        }
    }
}
