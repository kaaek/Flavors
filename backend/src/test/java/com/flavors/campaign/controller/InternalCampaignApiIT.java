package com.flavors.campaign.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.flavors.TestcontainersConfiguration;
import com.flavors.contracts.internal.v1.InternalCampaignsV1;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Campaign's internal API (InternalCampaignsV1) with real HTTP semantics: the shared key and no login. The interim
 * proof-submitted call of P2a is gone (saga S2 is an event, see CampaignEventHandlersIT).
 */
@Import(TestcontainersConfiguration.class)
@SpringBootTest
@AutoConfigureMockMvc
class InternalCampaignApiIT {

    private static final String KEY = "test-internal-key";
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
    void theInternalApiNeedsTheKeyButNoLogin() throws Exception {
        long campaignId = campaign("ACTIVE", 0);

        mvc.perform(get("/internal/campaigns/{id}/proof-context", campaignId)
                        .header(InternalCampaignsV1.KEY_HEADER, "wrong"))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/internal/campaigns/{id}/proof-context", campaignId))
                .andExpect(status().isUnauthorized());
        assertThat(campaignStatus(campaignId)).isEqualTo("ACTIVE");
    }

    private String campaignStatus(long campaignId) {
        return jdbc.queryForObject("SELECT status FROM campaign WHERE id = ?", String.class, campaignId);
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
