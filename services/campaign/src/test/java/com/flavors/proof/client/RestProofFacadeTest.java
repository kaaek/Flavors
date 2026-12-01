package com.flavors.proof.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.flavors.proof.api.ProofUnavailableException;
import com.flavors.proof.api.SubmissionRef;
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

/** Campaign's client of the proof service's internal API, against a small HTTP server standing in for it. */
class RestProofFacadeTest {

    private HttpServer server;
    private RestProofFacade facade;
    private final AtomicInteger status = new AtomicInteger(200);
    private final List<String> requests = new ArrayList<>();

    @BeforeEach
    void startFakeProof() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            requests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI() + " key="
                    + exchange.getRequestHeaders().getFirst("X-Flavors-Internal-Key"));
            byte[] body = "{\"id\":5,\"campaignId\":42,\"round\":2}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            if (status.get() == 200) {
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            } else {
                exchange.sendResponseHeaders(status.get(), -1);
            }
            exchange.close();
        });
        server.start();
        facade = new RestProofFacade("http://127.0.0.1:" + server.getAddress().getPort(), "secret-key");
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void findsASubmittedProofAndSendsTheInternalKey() {
        assertThat(facade.findSubmitted(42, 5)).contains(new SubmissionRef(5, 42, 2));
        assertThat(facade.latestSubmitted(42)).contains(new SubmissionRef(5, 42, 2));
        assertThat(requests).containsExactly(
                "GET /internal/proof/campaigns/42/submissions/5 key=secret-key",
                "GET /internal/proof/campaigns/42/submissions/latest key=secret-key");
    }

    @Test
    void aNotFoundIsAnEmptyAnswer() {
        status.set(404);

        assertThat(facade.findSubmitted(42, 5)).isEmpty();
        assertThat(facade.latestSubmitted(42)).isEmpty();
    }

    @Test
    void aFailureOrAnUnreachableServiceIsUnavailableNeverAnEmptyAnswer() {
        status.set(503);
        assertThatThrownBy(() -> facade.latestSubmitted(42)).isInstanceOf(ProofUnavailableException.class);
        status.set(401);
        assertThatThrownBy(() -> facade.findSubmitted(42, 5)).isInstanceOf(ProofUnavailableException.class);
        server.stop(0);
        assertThatThrownBy(() -> facade.latestSubmitted(42)).isInstanceOf(ProofUnavailableException.class);
    }
}
