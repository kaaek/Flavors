package com.flavors.proof.controller;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.flavors.TestcontainersConfiguration;
import com.flavors.contracts.internal.v1.InternalProofV1;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

/** The internal API campaign reads (InternalProofV1): protected by the shared key, no user needed, reads only. */
@Import(TestcontainersConfiguration.class)
@SpringBootTest
@AutoConfigureMockMvc
class InternalProofApiIT {

    private static final String KEY = "test-internal-key";

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcTemplate jdbc;

    @Test
    void aSentSubmissionIsReadByCampaignAndADraftIsNot() throws Exception {
        long campaignId = campaign();
        long draft = submission(campaignId, 1, "DRAFT");
        long sent = submission(campaignId, 2, "SUBMITTED");

        mvc.perform(get("/internal/proof/campaigns/{c}/submissions/{s}", campaignId, sent)
                        .header(InternalProofV1.KEY_HEADER, KEY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(sent))
                .andExpect(jsonPath("$.campaignId").value(campaignId))
                .andExpect(jsonPath("$.round").value(2));
        mvc.perform(get("/internal/proof/campaigns/{c}/submissions/{s}", campaignId, draft)
                        .header(InternalProofV1.KEY_HEADER, KEY))
                .andExpect(status().isNotFound());
        // A submission is only found under its own campaign.
        mvc.perform(get("/internal/proof/campaigns/{c}/submissions/{s}", campaignId + 1, sent)
                        .header(InternalProofV1.KEY_HEADER, KEY))
                .andExpect(status().isNotFound());
    }

    @Test
    void theLatestSentSubmissionIsTheHighestRound() throws Exception {
        long campaignId = campaign();
        submission(campaignId, 1, "SUBMITTED");
        long second = submission(campaignId, 2, "SUBMITTED");
        submission(campaignId, 3, "DRAFT");

        mvc.perform(get("/internal/proof/campaigns/{c}/submissions/latest", campaignId)
                        .header(InternalProofV1.KEY_HEADER, KEY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(second))
                .andExpect(jsonPath("$.round").value(2));
        mvc.perform(get("/internal/proof/campaigns/{c}/submissions/latest", campaignId + 1)
                        .header(InternalProofV1.KEY_HEADER, KEY))
                .andExpect(status().isNotFound());
    }

    @Test
    void withoutTheKeyOrWithAWrongOneNothingIsReadAndNoLoginIsNeededWithIt() throws Exception {
        long campaignId = campaign();
        mvc.perform(get("/internal/proof/campaigns/{c}/submissions/latest", campaignId))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/internal/proof/campaigns/{c}/submissions/latest", campaignId)
                        .header(InternalProofV1.KEY_HEADER, "wrong"))
                .andExpect(status().isUnauthorized());
    }

    private long campaign() {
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
                     start_date, last_posting_date)
                VALUES (?, ?, 'Internal', 'ACTIVE', 20000, 20000, current_date - 2, current_date + 2)
                RETURNING id
                """, Long.class, brandId, creatorId);
    }

    private long submission(long campaignId, int round, String status) {
        return jdbc.queryForObject("""
                INSERT INTO proof_submission (campaign_id, round, status, submitted_at)
                VALUES (?, ?, ?, CASE WHEN ? = 'SUBMITTED' THEN now() END) RETURNING id
                """, Long.class, campaignId, round, status, status);
    }

    private long user(String role) {
        return jdbc.queryForObject("INSERT INTO app_user (email, password_hash, role) VALUES (?, '{noop}x', ?) "
                + "RETURNING id", Long.class, UUID.randomUUID() + "@example.com", role);
    }
}
