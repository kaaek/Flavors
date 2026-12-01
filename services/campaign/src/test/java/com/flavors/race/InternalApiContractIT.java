package com.flavors.race;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.flavors.TestcontainersConfiguration;
import com.flavors.contracts.internal.v1.InternalCampaignsV1;
import com.flavors.platform.messaging.testing.ContractCatalog;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * EEC-95 P2c, campaign's internal REST contract (money-flow design section 3.5) from the provider side: the real
 * controller's JSON for the calls payment and proof make, checked against the versioned records of {@code libs/contracts}.
 * The consumers (the staged payment service and the proof service) build their clients from the same records and test them
 * against stubs ({@code RestCampaignFacadeTest}); this is the other half: what the live provider answers has exactly the
 * fields of the record, reads strictly into it, and keeps the semantics the saga relies on (a refusal is a 200 with an
 * outcome, not an error; another brand's campaign is a 404; activation is idempotent per charge; payment fails closed
 * on anything but {@code authorized=true}).
 */
@Import(TestcontainersConfiguration.class)
@SpringBootTest
@AutoConfigureMockMvc
class InternalApiContractIT {

    private static final String KEY = "test-internal-key";
    private static final JsonMapper STRICT = JsonMapper.builder().enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .enable(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES).build();

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;

    @Test
    void payabilityHasTheContractShapeAndAnswers404ForAnotherBrandsCampaign() throws Exception {
        Fixture f = campaign("AWAITING_PAYMENT");

        JsonNode body = json(mvc.perform(get("/internal/campaigns/{id}/payability", f.campaign()).param("brandId",
                Long.toString(f.brand())).header(InternalCampaignsV1.KEY_HEADER, KEY)).andExpect(status().isOk()).andReturn());

        ContractCatalog.assertExactShape(body, InternalCampaignsV1.Payability.class);
        var payability = STRICT.treeToValue(body, InternalCampaignsV1.Payability.class);
        assertThat(payability.payable()).isTrue();
        assertThat(payability.status()).isEqualTo("AWAITING_PAYMENT");
        assertThat(payability.agreedPriceCents()).isEqualTo(65_000L);
        assertThat(payability.brandId()).isEqualTo(f.brand());
        assertThat(payability.creatorId()).isEqualTo(f.creator());
        assertThat(payability.paymentDeadline()).isNotNull();

        mvc.perform(get("/internal/campaigns/{id}/payability", f.campaign()).param("brandId", Long.toString(f.brand() + 99))
                .header(InternalCampaignsV1.KEY_HEADER, KEY)).andExpect(status().isNotFound());
    }

    @Test
    void activationIsIdempotentPerChargeAndARefusalIsAnOutcomeNotAnError() throws Exception {
        Fixture open = campaign("AWAITING_PAYMENT");
        Fixture expired = campaign("EXPIRED");

        JsonNode first = activate(open, 501, 65_000);
        JsonNode again = activate(open, 501, 65_000);
        JsonNode other = activate(open, 502, 65_000);
        JsonNode late = activate(expired, 503, 65_000);

        for (JsonNode body : new JsonNode[] {first, again, other, late}) {
            ContractCatalog.assertExactShape(body, InternalCampaignsV1.ActivationResult.class);
            STRICT.treeToValue(body, InternalCampaignsV1.ActivationResult.class);
        }
        assertThat(first.get("outcome").asString()).isEqualTo("ACTIVATED");
        assertThat(first.get("status").asString()).isEqualTo("ACTIVE");
        assertThat(again.get("outcome").asString()).isEqualTo("ALREADY_ACTIVATED");
        assertThat(again.get("campaignVersion").asLong()).isEqualTo(first.get("campaignVersion").asLong());
        assertThat(other.get("outcome").asString()).isEqualTo("REFUSED");
        assertThat(other.get("reason").asString()).isEqualTo("OTHER_CHARGE_ACTIVATED");
        assertThat(late.get("outcome").asString()).isEqualTo("REFUSED");
        assertThat(late.get("reason").asString()).isEqualTo("NOT_AWAITING_PAYMENT");

        Fixture wrongAmount = campaign("AWAITING_PAYMENT");
        assertThat(activate(wrongAmount, 504, 64_999).get("reason").asString()).isEqualTo("AMOUNT_MISMATCH");
        mvc.perform(post("/internal/campaigns/{id}/activation", expired.campaign() + 100_000)
                .header(InternalCampaignsV1.KEY_HEADER, KEY).contentType(MediaType.APPLICATION_JSON)
                .content("{\"chargeTransactionId\":1,\"amountCents\":1}")).andExpect(status().isNotFound());
    }

    @Test
    void theReleaseAuthorizationIsFalseUntilCampaignAuthorizesAndThenNamesTheSubmissionAndTheCreator() throws Exception {
        Fixture f = campaign("PROOF_SUBMITTED");

        JsonNode before = releaseAuthorization(f);
        ContractCatalog.assertExactShape(before, InternalCampaignsV1.ReleaseAuthorization.class);
        assertThat(before.get("authorized").asBoolean()).isFalse(); // payment fails closed on anything but true
        assertThat(before.get("source").isNull()).isTrue();

        long submission = jdbc.queryForObject("INSERT INTO proof_submission (campaign_id, round, status, submitted_at) "
                + "VALUES (?, 1, 'SUBMITTED', now()) RETURNING id", Long.class, f.campaign());
        jdbc.update("UPDATE campaign SET release_authorized_at = now(), release_source = 'TIMER_C', "
                + "release_submission_id = ?, state_version = state_version + 1 WHERE id = ?", submission, f.campaign());

        JsonNode after = releaseAuthorization(f);
        var authorization = STRICT.treeToValue(after, InternalCampaignsV1.ReleaseAuthorization.class);
        assertThat(authorization.authorized()).isTrue();
        assertThat(authorization.source()).isEqualTo("TIMER_C");
        assertThat(authorization.submissionId()).isEqualTo(submission);
        assertThat(authorization.reviewId()).isNull(); // Timer C writes no review
        assertThat(authorization.creatorId()).isEqualTo(f.creator());
        assertThat(authorization.agreedPriceCents()).isEqualTo(65_000L);
        assertThat(authorization.campaignVersion()).isGreaterThan(0);
    }

    @Test
    void proofContextHasTheContractShape() throws Exception {
        Fixture f = campaign("ACTIVE");

        JsonNode body = json(mvc.perform(get("/internal/campaigns/{id}/proof-context", f.campaign())
                .header(InternalCampaignsV1.KEY_HEADER, KEY)).andExpect(status().isOk()).andReturn());

        ContractCatalog.assertExactShape(body, InternalCampaignsV1.ProofContext.class);
        var context = STRICT.treeToValue(body, InternalCampaignsV1.ProofContext.class);
        assertThat(context.status()).isEqualTo("ACTIVE");
        assertThat(context.brandId()).isEqualTo(f.brand());
        assertThat(context.creatorId()).isEqualTo(f.creator());
    }

    @Test
    void everyInternalCallNeedsTheKey() throws Exception {
        Fixture f = campaign("AWAITING_PAYMENT");
        mvc.perform(get("/internal/campaigns/{id}/payability", f.campaign()).param("brandId", Long.toString(f.brand())))
                .andExpect(status().isUnauthorized());
        mvc.perform(post("/internal/campaigns/{id}/activation", f.campaign()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"chargeTransactionId\":1,\"amountCents\":65000}")).andExpect(status().isUnauthorized());
        mvc.perform(get("/internal/campaigns/{id}/release-authorization", f.campaign())).andExpect(status().isUnauthorized());
        assertThat(jdbc.queryForObject("SELECT status FROM campaign WHERE id = ?", String.class, f.campaign()))
                .isEqualTo("AWAITING_PAYMENT");
    }

    // ---- helpers ---------------------------------------------------------------------------------------------------

    private JsonNode activate(Fixture f, long charge, long amount) throws Exception {
        return json(mvc.perform(post("/internal/campaigns/{id}/activation", f.campaign())
                .header(InternalCampaignsV1.KEY_HEADER, KEY).contentType(MediaType.APPLICATION_JSON)
                .content("{\"chargeTransactionId\":" + charge + ",\"amountCents\":" + amount + "}"))
                .andExpect(status().isOk()).andReturn());
    }

    private JsonNode releaseAuthorization(Fixture f) throws Exception {
        return json(mvc.perform(get("/internal/campaigns/{id}/release-authorization", f.campaign())
                .header(InternalCampaignsV1.KEY_HEADER, KEY)).andExpect(status().isOk()).andReturn());
    }

    private static JsonNode json(MvcResult result) throws Exception {
        return STRICT.readTree(result.getResponse().getContentAsString());
    }

    private Fixture campaign(String status) {
        long brand = user("BRAND");
        long creator = user("CREATOR");
        jdbc.update("INSERT INTO brand (user_id, business_name, contact_person, phone) VALUES (?, 'B', 'K', '1')", brand);
        jdbc.update("INSERT INTO creator_profile (user_id, display_name, food_category, location, price_min_cents, "
                + "price_max_cents) VALUES (?, 'C', 'Food', 'Beirut', 1000, 5000)", creator);
        long campaign = jdbc.queryForObject("""
                INSERT INTO campaign (brand_id, creator_id, name, status, price_offered_cents, agreed_price_cents,
                                      start_date, last_posting_date, sent_at, accepted_at, payment_deadline)
                VALUES (?, ?, 'Contract', ?, 50000, 65000, current_date + 1, current_date + 10,
                        now() - interval '2 days', now() - interval '1 day', now() + interval '2 days')
                RETURNING id
                """, Long.class, brand, creator, status);
        return new Fixture(brand, creator, campaign);
    }

    private long user(String role) {
        return jdbc.queryForObject("INSERT INTO app_user (email, password_hash, role) VALUES (?, '{noop}x', ?) RETURNING id",
                Long.class, UUID.randomUUID() + "@example.com", role);
    }

    private record Fixture(long brand, long creator, long campaign) {
    }
}
