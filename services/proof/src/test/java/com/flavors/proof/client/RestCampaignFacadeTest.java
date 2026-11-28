package com.flavors.proof.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.flavors.campaign.api.CampaignStatus;
import com.flavors.campaign.api.CampaignUnavailableException;
import com.flavors.campaign.api.ProofCampaign;
import com.flavors.contracts.internal.v1.InternalCampaignsV1;
import com.flavors.exception.DeliveryProofConflictException;
import com.flavors.exception.DeliveryProofNotFoundException;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The proof service's client of campaign's internal API, against a small HTTP server standing in for campaign. */
class RestCampaignFacadeTest {

    private HttpServer server;
    private RestCampaignFacade facade;
    private final AtomicReference<Reply> reply = new AtomicReference<>();
    private final List<String> requests = new ArrayList<>();

    record Reply(int status, String body) {
    }

    @BeforeEach
    void startFakeCampaign() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            requests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI() + " key="
                    + exchange.getRequestHeaders().getFirst(InternalCampaignsV1.KEY_HEADER) + " idem="
                    + exchange.getRequestHeaders().getFirst(InternalCampaignsV1.IDEMPOTENCY_HEADER) + " body="
                    + new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            Reply r = reply.get();
            byte[] body = r.body().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(r.status(), body.length == 0 ? -1 : body.length);
            if (body.length > 0) {
                exchange.getResponseBody().write(body);
            }
            exchange.close();
        });
        server.start();
        facade = new RestCampaignFacade("http://127.0.0.1:" + server.getAddress().getPort(), "secret-key");
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private static final String CONTEXT = """
            {"id":42,"name":"Summer","status":"ACTIVE","brandId":9,"creatorId":7,"currentProofRound":2,
             "proofReviewDeadline":null,"screenshotsRequired":true}""";

    @Test
    void readsTheProofContextWithTheInternalKey() {
        reply.set(new Reply(200, CONTEXT));

        ProofCampaign campaign = facade.proofCampaign(42);

        assertThat(campaign).isEqualTo(new ProofCampaign(42, "Summer", CampaignStatus.ACTIVE, 9L, 7L, 2, null, true));
        assertThat(requests).containsExactly("GET /internal/campaigns/42/proof-context key=secret-key idem=null body=");
    }

    @Test
    void theCreatorAndBrandViewsKeepTheMonolithsOwnershipRules() {
        reply.set(new Reply(200, CONTEXT));

        assertThat(facade.proofCampaignForCreator(7, 42).id()).isEqualTo(42);
        assertThat(facade.proofCampaignForBrand(9, 42).id()).isEqualTo(42);
        assertThatThrownBy(() -> facade.proofCampaignForCreator(8, 42)).isInstanceOf(DeliveryProofNotFoundException.class);
        assertThatThrownBy(() -> facade.proofCampaignForBrand(8, 42)).isInstanceOf(DeliveryProofNotFoundException.class);
        reply.set(new Reply(200, CONTEXT.replace("\"ACTIVE\"", "\"DRAFT\"")));
        assertThatThrownBy(() -> facade.proofCampaignForCreator(7, 42)).isInstanceOf(DeliveryProofNotFoundException.class);
    }

    @Test
    void acceptSendsTheRoundWithItsIdempotencyKey() {
        reply.set(new Reply(200, CONTEXT.replace("\"ACTIVE\"", "\"PROOF_SUBMITTED\"")));
        Instant at = Instant.parse("2026-11-29T10:00:00Z");

        ProofCampaign accepted = facade.acceptProofSubmission(42, 2, at, at.plusSeconds(3600));

        assertThat(accepted.status()).isEqualTo(CampaignStatus.PROOF_SUBMITTED);
        assertThat(requests).singleElement().satisfies(request -> {
            assertThat(request).startsWith("POST /internal/campaigns/42/proof-submitted key=secret-key idem=42:2");
            assertThat(request).contains("\"round\":2").contains("2026-11-29T10:00:00Z");
        });
    }

    @Test
    void aRefusalIsAConflictANotFoundIsNotFoundAndEverythingElseIsUnavailable() {
        reply.set(new Reply(409, "{\"detail\":\"The campaign no longer accepts proof for round 2 (it is CANCELLED).\"}"));
        assertThatThrownBy(() -> facade.acceptProofSubmission(42, 2, Instant.now(), Instant.now()))
                .isInstanceOf(DeliveryProofConflictException.class).hasMessageContaining("CANCELLED");

        reply.set(new Reply(404, "{}"));
        assertThatThrownBy(() -> facade.proofCampaign(42)).isInstanceOf(DeliveryProofNotFoundException.class);

        reply.set(new Reply(503, "{}"));
        assertThatThrownBy(() -> facade.acceptProofSubmission(42, 2, Instant.now(), Instant.now()))
                .isInstanceOf(CampaignUnavailableException.class);
        reply.set(new Reply(401, "{}"));
        assertThatThrownBy(() -> facade.proofCampaign(42)).isInstanceOf(CampaignUnavailableException.class);
    }

    @Test
    void anUnreachableCampaignIsUnavailable() {
        server.stop(0);

        assertThatThrownBy(() -> facade.acceptProofSubmission(42, 2, Instant.now(), Instant.now()))
                .isInstanceOf(CampaignUnavailableException.class);
        assertThatThrownBy(() -> facade.proofCampaign(42)).isInstanceOf(CampaignUnavailableException.class);
    }
}
