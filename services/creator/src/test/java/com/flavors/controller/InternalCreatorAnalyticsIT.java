package com.flavors.controller;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.flavors.TestcontainersConfiguration;
import com.flavors.contracts.internal.v1.InternalCreatorsV1;
import com.flavors.creator.CreatorApplication;
import com.flavors.support.CreatorFixtures;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

@SpringBootTest(classes = CreatorApplication.class, properties = "flavors.internal.key=test-internal-key")
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class InternalCreatorAnalyticsIT {

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;

    @Test
    void sumsOnlyTheAssignedCampaignPostsFromTheCreatorsAccounts() throws Exception {
        long creator = createCreator();
        long account = socialAccount(creator);
        long secondAccount = socialAccount(creator);
        long otherAccount = socialAccount(createCreator());
        long campaign = campaign(creator);
        long anotherCampaign = campaign(creator);
        metrics(account, campaign, 100);
        metrics(secondAccount, campaign, 200);
        metrics(account, null, 500);
        metrics(account, anotherCampaign, 600);
        metrics(otherAccount, campaign, 700);

        mvc.perform(get(InternalCreatorsV1.ENGAGEMENT_PATH, creator, campaign)
                        .header(InternalCreatorsV1.KEY_HEADER, "wrong-key"))
                .andExpect(status().isUnauthorized());
        mvc.perform(get(InternalCreatorsV1.ENGAGEMENT_PATH, creator, campaign)
                        .header(InternalCreatorsV1.KEY_HEADER, "test-internal-key"))
                .andExpect(status().isOk())
                .andExpect(content().json("{\"views\":300,\"likes\":30,\"comments\":4,\"shares\":2}",
                        JsonCompareMode.STRICT));
        mvc.perform(get(InternalCreatorsV1.ENGAGEMENT_PATH, creator, Long.MAX_VALUE)
                        .header(InternalCreatorsV1.KEY_HEADER, "test-internal-key"))
                .andExpect(status().isOk())
                .andExpect(content().json("{\"views\":0,\"likes\":0,\"comments\":0,\"shares\":0}",
                        JsonCompareMode.STRICT));
    }

    @Test
    void freshnessGivesTheLastPullAndWhetherTheAccountsBehindThePostsStillPull() throws Exception {
        long creator = createCreator();
        long account = socialAccount(creator);
        long secondAccount = socialAccount(creator);
        long campaign = campaign(creator);
        long anotherCampaign = campaign(creator);
        metrics(account, campaign, 100, "2030-01-02T09:00:00Z");
        metrics(secondAccount, campaign, 200, "2030-01-01T09:00:00Z");
        metrics(account, anotherCampaign, 600, "2030-01-03T09:00:00Z");

        mvc.perform(get(InternalCreatorsV1.ENGAGEMENT_FRESHNESS_PATH, creator, campaign)
                        .header(InternalCreatorsV1.KEY_HEADER, "wrong-key"))
                .andExpect(status().isUnauthorized());
        freshness(creator, campaign).andExpect(content().json("""
                {"lastUpdatedAt":"2030-01-02T09:00:00Z","accountConnected":true}
                """, JsonCompareMode.STRICT));

        // EX-F13.1.3: an account behind the posts is disconnected; the last figures keep their time.
        jdbc.update("UPDATE social_account SET status = 'NEEDS_RECONNECTION' WHERE id = ?", secondAccount);
        freshness(creator, campaign).andExpect(content().json("""
                {"lastUpdatedAt":"2030-01-02T09:00:00Z","accountConnected":false}
                """, JsonCompareMode.STRICT));
        mvc.perform(get(InternalCreatorsV1.ENGAGEMENT_PATH, creator, campaign)
                        .header(InternalCreatorsV1.KEY_HEADER, "test-internal-key"))
                .andExpect(status().isOk())
                .andExpect(content().json("{\"views\":300,\"likes\":30,\"comments\":4,\"shares\":2}",
                        JsonCompareMode.STRICT));

        // No post linked yet: connected while she has at least one connected account.
        long noPostYet = campaign(creator);
        freshness(creator, noPostYet).andExpect(content().json("""
                {"lastUpdatedAt":null,"accountConnected":true}
                """, JsonCompareMode.STRICT));
        jdbc.update("UPDATE social_account SET status = 'NEEDS_RECONNECTION' WHERE creator_id = ?", creator);
        freshness(creator, noPostYet).andExpect(content().json("""
                {"lastUpdatedAt":null,"accountConnected":false}
                """, JsonCompareMode.STRICT));
    }

    private ResultActions freshness(long creator, long campaign) throws Exception {
        return mvc.perform(get(InternalCreatorsV1.ENGAGEMENT_FRESHNESS_PATH, creator, campaign)
                        .header(InternalCreatorsV1.KEY_HEADER, "test-internal-key"))
                .andExpect(status().isOk());
    }

    private long createCreator() {
        long id = CreatorFixtures.newUser(jdbc, "CREATOR");
        jdbc.update("""
                INSERT INTO creator_profile (user_id, display_name, food_category, location, price_min_cents,
                    price_max_cents) VALUES (?, 'Creator', 'Food', 'Beirut', 1000, 5000)
                """, id);
        return id;
    }

    private long socialAccount(long creatorId) {
        return jdbc.queryForObject("""
                INSERT INTO social_account (creator_id, platform, external_id)
                VALUES (?, 'INSTAGRAM', gen_random_uuid()::text) RETURNING id
                """, Long.class, creatorId);
    }

    private long campaign(long creator) {
        long brand = CreatorFixtures.newUser(jdbc, "BRAND");
        jdbc.update("""
                INSERT INTO brand (user_id, business_name, contact_person, phone)
                VALUES (?, 'Brand', 'Contact', '5551234')
                """, brand);
        return jdbc.queryForObject("""
                INSERT INTO campaign (brand_id, creator_id, name) VALUES (?, ?, 'Campaign') RETURNING id
                """, Long.class, brand, creator);
    }

    private void metrics(long account, Long campaign, long views, String pulledAt) {
        jdbc.update("""
                INSERT INTO social_post_metric (social_account_id, campaign_id, external_post_id, views, likes,
                    comments, shares, pulled_at)
                VALUES (?, ?, gen_random_uuid()::text, ?, ?, 2, 1, CAST(? AS timestamptz))
                """, account, campaign, views, views / 10, pulledAt);
    }

    private void metrics(long account, Long campaign, long views) {
        jdbc.update("""
                INSERT INTO social_post_metric (social_account_id, campaign_id, external_post_id, views, likes,
                    comments, shares, pulled_at)
                VALUES (?, ?, gen_random_uuid()::text, ?, ?, 2, 1, now())
                """, account, campaign, views, views / 10);
    }
}
