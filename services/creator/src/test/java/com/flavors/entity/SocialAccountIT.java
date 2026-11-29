package com.flavors.entity;

import static com.flavors.support.CreatorFixtures.newUser;
import static org.assertj.core.api.Assertions.assertThat;

import com.flavors.TestcontainersConfiguration;
import com.flavors.creator.CreatorApplication;
import com.flavors.enums.SocialAccountStatus;
import com.flavors.repository.CreatorProfileRepository;
import com.flavors.repository.SocialAccountRepository;
import com.flavors.repository.SocialAccountTokenRepository;
import com.flavors.repository.SocialPostMetricRepository;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Checks that the entity matches the V2 table. The rows are inserted with SQL (the way the
 * daily pull will leave them), then read back through the entity.
 */
@Import(TestcontainersConfiguration.class)
@SpringBootTest(classes = CreatorApplication.class)
class SocialAccountIT {

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    CreatorProfileRepository profiles;

    @Autowired
    SocialAccountRepository socialAccounts;

    @Autowired
    SocialAccountTokenRepository tokens;

    @Autowired
    SocialPostMetricRepository metrics;

    @Autowired
    TransactionTemplate transaction;

    private long newCreator() {
        long id = newUser(jdbc, "CREATOR");
        profiles.save(new CreatorProfile(id, "Lara", "Burgers", "Beirut", 1000, 5000));
        return id;
    }

    @Test
    void readsAConnectedAccountWithItsNumbers() {
        long creator = newCreator();
        jdbc.update("""
                INSERT INTO social_account (creator_id, platform, external_id, followers, engagement_rate, last_pulled_at)
                VALUES (?, 'instagram', ?, 12000, 4.25, now())
                """, creator, UUID.randomUUID().toString());

        List<SocialAccount> accounts = socialAccounts.findByCreatorId(creator);

        assertThat(accounts).hasSize(1);
        SocialAccount account = accounts.get(0);
        assertThat(account.getPlatform()).isEqualTo("instagram");
        assertThat(account.getStatus()).isEqualTo(SocialAccountStatus.CONNECTED);
        assertThat(account.getFollowers()).isEqualTo(12000);
        assertThat(account.getEngagementRate()).isEqualByComparingTo("4.25");
        assertThat(account.getLastPulledAt()).isNotNull();
    }

    // FR-F1.9: after a failed pull the last figures stay, with their old time, and the account
    // is flagged NEEDS_RECONNECTION.
    @Test
    void needsReconnectionKeepsTheLastFiguresAndTheOldTime() {
        long creator = newCreator();
        jdbc.update("""
                INSERT INTO social_account (creator_id, platform, external_id, status, followers, engagement_rate, last_pulled_at)
                VALUES (?, 'instagram', ?, 'NEEDS_RECONNECTION', 9000, 3.10, now() - interval '2 days')
                """, creator, UUID.randomUUID().toString());

        SocialAccount account = socialAccounts.findByCreatorId(creator).get(0);

        assertThat(account.getStatus()).isEqualTo(SocialAccountStatus.NEEDS_RECONNECTION);
        assertThat(account.getFollowers()).isEqualTo(9000);
        assertThat(account.getLastPulledAt()).isBefore(Instant.now().minus(1, ChronoUnit.DAYS));
    }

    @Test
    void creatorWithNoAccountsGetsAnEmptyList() {
        assertThat(socialAccounts.findByCreatorId(newCreator())).isEmpty();
    }

    @Test
    void storesAndClearsTokenWhileHoldingTheAccountLock() {
        long accountId = socialAccounts.saveAndFlush(
                new SocialAccount(newCreator(), "instagram", UUID.randomUUID().toString())).getId();
        byte[] token = {1, 2, 3};

        transaction.executeWithoutResult(status -> {
            assertThat(socialAccounts.lockById(accountId)).isPresent();
            tokens.store(accountId, token);
        });
        assertThat(tokens.find(accountId)).hasValueSatisfying(stored -> assertThat(stored).containsExactly(token));

        transaction.executeWithoutResult(status -> {
            assertThat(socialAccounts.lockById(accountId)).isPresent();
            tokens.clear(accountId);
        });
        assertThat(tokens.find(accountId)).isEmpty();
    }

    @Test
    void savesAndReloadsAnUnlinkedPostMetric() {
        long accountId = socialAccounts.saveAndFlush(
                new SocialAccount(newCreator(), "instagram", UUID.randomUUID().toString())).getId();
        Instant pulledAt = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        SocialPostMetric metric = new SocialPostMetric(accountId, "post-1");
        metric.record(100, 5, 3, 1, pulledAt);
        metrics.saveAndFlush(metric);

        SocialPostMetric loaded = metrics.findBySocialAccountIdAndExternalPostId(accountId, "post-1").orElseThrow();
        assertThat(loaded.getViews()).isEqualTo(100);
        assertThat(loaded.getPulledAt()).isEqualTo(pulledAt);
        assertThat(loaded.getCampaignId()).isNull();
        assertThat(metrics.existsBySocialAccountIdAndCampaignIdIsNotNull(accountId)).isFalse();
    }
}
