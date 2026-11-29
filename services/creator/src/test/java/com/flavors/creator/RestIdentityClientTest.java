package com.flavors.creator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.flavors.platform.security.Role;
import com.flavors.exception.DuplicateEmailException;
import com.flavors.exception.IdentityUnavailableException;
import com.flavors.service.IdentityClient;
import com.flavors.service.impl.RestIdentityClient;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The registration flow's HTTP calls to identity's internal API, against a stub server. */
class RestIdentityClientTest {

    private HttpServer server;
    private final AtomicInteger status = new AtomicInteger(201);
    private final List<String> requests = new ArrayList<>();
    private IdentityClient client;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            requests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI() + " key="
                    + exchange.getRequestHeaders().getFirst("X-Flavors-Internal-Key") + " idem="
                    + (exchange.getRequestHeaders().getFirst("Idempotency-Key") != null) + " body="
                    + new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] body = "{\"id\":42,\"email\":\"a@example.com\",\"role\":\"CREATOR\",\"status\":\"PENDING_PROFILE\"}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status.get(), status.get() == 204 ? -1 : body.length);
            if (status.get() != 204) {
                exchange.getResponseBody().write(body);
            }
            exchange.close();
        });
        server.start();
        client = new RestIdentityClient(new IdentityClientConfig().identityRestClient("http://127.0.0.1:" + server.getAddress().getPort(), "test-key"));
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void createsAPendingUserWithTheInternalKeyAndAnIdempotencyKey() {
        IdentityClient.CreatedUser user = client.createPending("a@example.com", "pw-12345", Role.CREATOR);

        assertThat(user).isEqualTo(new IdentityClient.CreatedUser(42, "a@example.com", Role.CREATOR));
        assertThat(requests).singleElement().satisfies(request -> assertThat(request)
                .startsWith("POST /internal/users key=test-key idem=true")
                .contains("\"email\":\"a@example.com\"", "\"password\":\"pw-12345\"", "\"role\":\"CREATOR\""));
    }

    @Test
    void aTakenEmailBecomesTheSameDuplicateEmailErrorAsBefore() {
        status.set(409);

        assertThatThrownBy(() -> client.createPending("a@example.com", "pw-12345", Role.CREATOR))
                .isInstanceOf(DuplicateEmailException.class);
    }

    @Test
    void anyOtherRefusalMeansIdentityIsUnavailable() {
        status.set(503);

        assertThatThrownBy(() -> client.createPending("a@example.com", "pw-12345", Role.CREATOR))
                .isInstanceOf(IdentityUnavailableException.class);
        assertThatThrownBy(() -> client.activate(42)).isInstanceOf(IdentityUnavailableException.class);
    }

    @Test
    void activatesAndDeletesPendingUsers() {
        status.set(200);
        client.activate(42);
        status.set(204);
        client.deletePending(42);

        assertThat(requests).hasSize(2);
        assertThat(requests.get(0)).startsWith("POST /internal/users/42/activate key=test-key");
        assertThat(requests.get(1)).startsWith("DELETE /internal/users/42/pending key=test-key");
    }

    @Test
    void deletingAnAlreadyActiveUserIsRefusedByIdentityAndNeverThrows() {
        status.set(409);

        assertThatCode(() -> client.deletePending(42)).doesNotThrowAnyException();
        assertThat(requests).singleElement().satisfies(r -> assertThat(r).startsWith("DELETE /internal/users/42/pending"));
    }

    @Test
    void anUnreachableIdentityNeverMakesCleanupThrow() {
        server.stop(0);

        assertThatCode(() -> client.deletePending(42)).doesNotThrowAnyException();
        assertThatThrownBy(() -> client.createPending("a@example.com", "pw-12345", Role.CREATOR))
                .isInstanceOf(IdentityUnavailableException.class);
    }
}
