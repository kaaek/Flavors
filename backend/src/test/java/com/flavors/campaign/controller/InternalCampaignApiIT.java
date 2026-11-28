package com.flavors.campaign.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.flavors.TestcontainersConfiguration;
import com.flavors.contracts.internal.v1.InternalCampaignsV1;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Campaign's internal API for the proof service (InternalCampaignsV1) with real HTTP semantics: the shared key, no
 * login, the row lock and re-check, and the idempotent repeat. This is the receiving end of the interim partial saga.
 */
@Import(TestcontainersConfiguration.class)
@SpringBootTest
@AutoConfigureMockMvc
class InternalCampaignApiIT {

    private static final String KEY = "test-internal-key";
    private static final String SUBMITTED = """
            {"round":1,"submittedAt":"2026-11-29T10:00:00Z","reviewDeadline":"2026-12-04T10:00:00Z"}""";

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcTemplate jdbc;

    @Test
    void theProofContextIsAPlainReadForTheProofService() throws Exception {
        long campaignId = campaign("ACTIVE", 0);

        mvc.perform(get("/internal/campaigns/{id}/proof-context", campaignId).header(InternalCampaignsV1.KEY_HEADER, KEY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(campaignId))
                .andExpect(jsonPath("$.status").value("ACTIVE"))
                .andExpect(jsonPath("$.currentProofRound").value(1))
                .andExpect(jsonPath("$.screenshotsRequired").value(false));
        mvc.perform(get("/internal/campaigns/{id}/proof-context", campaignId + 1000)
                        .header(InternalCampaignsV1.KEY_HEADER, KEY))
                .andExpect(status().isNotFound());
    }

    @Test
    void acceptingTheProofMovesTheCampaignAndStartsTimerC() throws Exception {
        long campaignId = campaign("ACTIVE", 0);

        mvc.perform(submitted(campaignId, SUBMITTED))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PROOF_SUBMITTED"));

        assertThat(campaignStatus(campaignId)).isEqualTo("PROOF_SUBMITTED");
        assertThat(deadline(campaignId)).isEqualTo(Instant.parse("2026-12-04T10:00:00Z"));
    }

    @Test
    void aRepeatOfTheSameCallIsIdempotentAndChangesNothing() throws Exception {
        long campaignId = campaign("ACTIVE", 0);
        mvc.perform(submitted(campaignId, SUBMITTED)).andExpect(status().isOk());
        Instant deadline = deadline(campaignId);

        mvc.perform(submitted(campaignId, SUBMITTED.replace("2026-12-04", "2027-01-01")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PROOF_SUBMITTED"));

        assertThat(deadline(campaignId)).isEqualTo(deadline);
    }

    @Test
    void aCampaignThatMovedOnRefusesWithAConflictAndStaysAsItWas() throws Exception {
        for (String state : new String[] {"CANCELLED", "EXPIRED", "DISPUTED", "COMPLETED"}) {
            long campaignId = campaign(state, 0);
            mvc.perform(submitted(campaignId, SUBMITTED))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.detail").value(org.hamcrest.Matchers.containsString(state)));
            assertThat(campaignStatus(campaignId)).isEqualTo(state);
            assertThat(deadline(campaignId)).isNull();
        }
        // Another round than the open one is refused too, even while the campaign is accepting proof.
        long second = campaign("CORRECTIONS_REQUESTED", 1);
        mvc.perform(submitted(second, SUBMITTED)).andExpect(status().isConflict());
        mvc.perform(submitted(second, SUBMITTED.replace("\"round\":1", "\"round\":2"))).andExpect(status().isOk());
        assertThat(campaignStatus(second)).isEqualTo("PROOF_SUBMITTED");
    }

    @Test
    void anUnknownCampaignIsNotFound() throws Exception {
        mvc.perform(submitted(campaign("ACTIVE", 0) + 1000, SUBMITTED)).andExpect(status().isNotFound());
    }

    @Test
    void theInternalApiNeedsTheKeyButNoLogin() throws Exception {
        long campaignId = campaign("ACTIVE", 0);

        mvc.perform(post("/internal/campaigns/{id}/proof-submitted", campaignId)
                        .contentType(MediaType.APPLICATION_JSON).content(SUBMITTED))
                .andExpect(status().isUnauthorized());
        mvc.perform(post("/internal/campaigns/{id}/proof-submitted", campaignId)
                        .header(InternalCampaignsV1.KEY_HEADER, "wrong")
                        .contentType(MediaType.APPLICATION_JSON).content(SUBMITTED))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/internal/campaigns/{id}/proof-context", campaignId))
                .andExpect(status().isUnauthorized());
        assertThat(campaignStatus(campaignId)).isEqualTo("ACTIVE");
    }

    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder submitted(long campaignId,
                                                                                                String body) {
        return post("/internal/campaigns/{id}/proof-submitted", campaignId)
                .header(InternalCampaignsV1.KEY_HEADER, KEY)
                .header(InternalCampaignsV1.IDEMPOTENCY_HEADER, InternalCampaignsV1.proofSubmittedKey(campaignId, 1))
                .contentType(MediaType.APPLICATION_JSON).content(body);
    }

    private String campaignStatus(long campaignId) {
        return jdbc.queryForObject("SELECT status FROM campaign WHERE id = ?", String.class, campaignId);
    }

    private Instant deadline(long campaignId) {
        return jdbc.queryForObject("SELECT proof_review_deadline FROM campaign WHERE id = ?", Instant.class,
                campaignId);
    }

    private long campaign(String status, int correctionRoundsUsed) {
        long brandId = user("BRAND");
        long creatorId = user("CREATOR");
        jdbc.update("INSERT INTO brand (user_id, business_name, contact_person, phone) VALUES (?, 'B', 'K', '1')",
                brandId);
        jdbc.update("""
                INSERT INTO creator_profile (user_id, display_name, food_category, location, price_min_cents,
                    price_max_cents) VALUES (?, 'C', 'Food', 'Beirut', 10000, 30000)
                """, creatorId);
        return jdbc.queryForObject("""
                INSERT INTO campaign
                    (brand_id, creator_id, name, status, price_offered_cents, agreed_price_cents,
                     start_date, last_posting_date, correction_rounds_used)
                VALUES (?, ?, 'Internal', ?, 20000, 20000, current_date - 2, current_date + 2, ?)
                RETURNING id
                """, Long.class, brandId, creatorId, status, correctionRoundsUsed);
    }

    private long user(String role) {
        return jdbc.queryForObject("INSERT INTO app_user (email, password_hash, role) VALUES (?, '{noop}x', ?) "
                + "RETURNING id", Long.class, UUID.randomUUID() + "@example.com", role);
    }
}
