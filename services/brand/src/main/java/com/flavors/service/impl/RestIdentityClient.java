package com.flavors.service.impl;

import com.flavors.contracts.internal.v1.InternalUsersV1;
import com.flavors.platform.security.Role;
import com.flavors.exception.DuplicateEmailException;
import com.flavors.exception.IdentityUnavailableException;
import com.flavors.service.IdentityClient;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

/**
 * Calls identity's {@code /internal/users} API over the cluster or compose network (never through the gateway).
 * The shared key travels in {@code X-Flavors-Internal-Key}; {@code FLAVORS_IDENTITY_URL} and
 * {@code FLAVORS_INTERNAL_KEY} come from the environment.
 */
@Service
public class RestIdentityClient implements IdentityClient {

    private static final Logger log = LoggerFactory.getLogger(RestIdentityClient.class);

    private final RestClient http;

    public RestIdentityClient(@Value("${flavors.identity.base-url}") String baseUrl,
                              @Value("${flavors.identity.internal-key:}") String internalKey) {
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(client);
        factory.setReadTimeout(Duration.ofSeconds(10));
        this.http = RestClient.builder().requestFactory(factory).baseUrl(baseUrl)
                .defaultHeader(InternalUsersV1.KEY_HEADER, internalKey).build();
    }

    @Override
    public CreatedUser createPending(String email, String password, Role role) {
        try {
            InternalUsersV1.User user = http.post().uri("/internal/users")
                    // A repeated call with the same key returns the first answer instead of a second account.
                    .header("Idempotency-Key", UUID.randomUUID().toString())
                    .body(new InternalUsersV1.CreateRequest(email, password, role.name()))
                    .retrieve().body(InternalUsersV1.User.class);
            return new CreatedUser(user.id(), user.email(), Role.valueOf(user.role()));
        } catch (RestClientResponseException e) {
            if (e.getStatusCode().isSameCodeAs(HttpStatus.CONFLICT)) {
                throw new DuplicateEmailException();
            }
            throw new IdentityUnavailableException("Identity refused the registration: HTTP "
                    + e.getStatusCode().value(), e);
        } catch (RestClientException e) {
            throw new IdentityUnavailableException("Identity could not be reached", e);
        }
    }

    @Override
    public void activate(long userId) {
        try {
            http.post().uri("/internal/users/{id}/activate", userId).retrieve().toBodilessEntity();
        } catch (RestClientException e) {
            throw new IdentityUnavailableException("Identity could not activate user " + userId, e);
        }
    }

    @Override
    public void deletePending(long userId) {
        try {
            http.delete().uri("/internal/users/{id}/pending", userId).retrieve().toBodilessEntity();
        } catch (RestClientException e) {
            // Identity's sweeper removes it later; the original failure is what the caller reports.
            log.warn("Could not delete pending user {}; identity's sweeper will: {}", userId, e.toString());
        }
    }
}
