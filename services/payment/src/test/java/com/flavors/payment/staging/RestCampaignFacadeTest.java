package com.flavors.payment.staging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.flavors.campaign.api.ActivationResult;
import com.flavors.campaign.api.CampaignStatus;
import com.flavors.campaign.api.CampaignUnavailableException;
import com.flavors.contracts.internal.v1.InternalCampaignsV1;
import com.flavors.exception.CampaignNotFoundException;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class RestCampaignFacadeTest {

    private HttpServer server;
    private RestCampaignFacade campaigns;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
        campaigns = new RestCampaignFacade("http://127.0.0.1:" + server.getAddress().getPort(), "test-key");
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    @Test
    void mapsThePublishedPayabilityActivationAndReleaseChecks() {
        var query = answer("payability", 200, """
                {"payable":true,"status":"AWAITING_PAYMENT","agreedPriceCents":20003,
                 "paymentDeadline":"2030-04-24T08:00:00Z","brandId":7,"creatorId":9,"name":"Lunch","campaignVersion":11}
                """);
        var activation = answer("activation", 200, """
                {"outcome":"ALREADY_ACTIVATED","status":"ACTIVE","campaignVersion":12}
                """);
        var authorization = answer("release-authorization", 200, """
                {"authorized":true,"source":"APPROVAL","submissionId":21,"reviewId":22,
                 "creatorId":9,"agreedPriceCents":20003,"campaignVersion":13}
                """);

        var state = campaigns.payability(7, 42, Instant.EPOCH);
        assertThat(state.payable()).isTrue();
        assertThat(state.agreedPriceCents()).isEqualTo(20003L);
        assertThat(state.paymentDeadline()).isEqualTo(Instant.parse("2030-04-24T08:00:00Z"));
        assertThat(query.get().query()).isEqualTo("brandId=7");
        assertThat(query.get().key()).isEqualTo("test-key");

        var result = campaigns.activate(42, 10, 20003);
        assertThat(result.outcome()).isEqualTo(ActivationResult.Outcome.ALREADY_ACTIVATED);
        assertThat(result.status()).isEqualTo(CampaignStatus.ACTIVE);
        assertThat(activation.get().method()).isEqualTo("POST");
        assertThat(new JsonMapper().readValue(activation.get().body(), InternalCampaignsV1.Activation.class))
                .isEqualTo(new InternalCampaignsV1.Activation(10, 20003));

        var release = campaigns.releaseAuthorization(42);
        assertThat(release.authorized()).isTrue();
        assertThat(release.reviewId()).isEqualTo(22L);
        assertThat(release.campaignVersion()).isEqualTo(13);
        assertThat(authorization.get().method()).isEqualTo("GET");
    }

    @Test
    void mapsAnUnconfirmedCampaignToNonPayableAndRefusedActivation() {
        answer("payability", 200, """
                {"payable":false,"status":"AWAITING_CREATOR_RECONFIRMATION","agreedPriceCents":20003,
                 "paymentDeadline":null,"brandId":7,"creatorId":9,"name":"Lunch","campaignVersion":11}
                """);
        answer("activation", 200, """
                {"outcome":"REFUSED","reason":"NOT_AWAITING_PAYMENT",
                 "status":"AWAITING_CREATOR_RECONFIRMATION","campaignVersion":11}
                """);

        var state = campaigns.payability(7, 42, Instant.EPOCH);
        assertThat(state.status()).isEqualTo(CampaignStatus.AWAITING_CREATOR_RECONFIRMATION);
        assertThat(state.payable()).isFalse();
        assertThat(state.paymentDeadline()).isNull();

        var activation = campaigns.activate(42, 10, 20003);
        assertThat(activation.outcome()).isEqualTo(ActivationResult.Outcome.REFUSED);
        assertThat(activation.reason()).isEqualTo("NOT_AWAITING_PAYMENT");
        assertThat(activation.status()).isEqualTo(CampaignStatus.AWAITING_CREATOR_RECONFIRMATION);
    }

    @Test
    void distinguishesMissingCampaignsFromUnavailableDecisions() {
        answer("payability", 404, "");
        answer("activation", 200, "");
        answer("release-authorization", 503, "");
        assertThatThrownBy(() -> campaigns.payability(7, 42, Instant.EPOCH))
                .isInstanceOf(CampaignNotFoundException.class);
        assertThatThrownBy(() -> campaigns.activate(42, 10, 20003))
                .isInstanceOf(CampaignUnavailableException.class);
        assertThatThrownBy(() -> campaigns.releaseAuthorization(42))
                .isInstanceOf(CampaignUnavailableException.class);
    }

    private AtomicReference<Request> answer(String endpoint, int status, String json) {
        var seen = new AtomicReference<Request>();
        server.createContext("/internal/campaigns/42/" + endpoint, exchange -> {
            try (exchange) {
                seen.set(new Request(exchange.getRequestMethod(), exchange.getRequestURI().getRawQuery(),
                        exchange.getRequestHeaders().getFirst(InternalCampaignsV1.KEY_HEADER),
                        new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
                byte[] body = json.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
                exchange.getResponseBody().write(body);
            }
        });
        return seen;
    }

    private record Request(String method, String query, String key, String body) {
    }
}
