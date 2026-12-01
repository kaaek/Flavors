package com.flavors.notification;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/** TC-F18.1.4 (day 3): a brand that has not reviewed by day 3 gets one reminder. */
@SpringBootTest
@Import(NotificationIT.Containers.class)
class ProofReviewReminderIT {

    @Autowired JdbcTemplate jdbc;
    @Autowired ProofReviewReminder reminder;
    @Autowired TransactionTemplate transaction;

    private long brand;
    private long creator;

    @BeforeEach
    void accounts() {
        brand = user("BRAND");
        creator = user("CREATOR");
        jdbc.update("""
                INSERT INTO brand (user_id, business_name, contact_person, phone)
                VALUES (?, 'Brand', 'Contact', '5551234')
                """, brand);
        jdbc.update("""
                INSERT INTO creator_profile (user_id, display_name, food_category, location, price_min_cents,
                    price_max_cents) VALUES (?, 'Creator', 'Food', 'Beirut', 5000, 10000)
                """, creator);
    }

    @Test
    void theBrandIsRemindedPastDay3AndOnlyOnce() {
        long campaign = campaignWithDeadlineIn("1 day"); // five-day period, so day 4: past day 3

        reminder.remindDue();
        assertThat(reminders(campaign)).isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "SELECT message FROM notification WHERE campaign_id = ? AND type = 'PROOF_REVIEW_REMINDER'",
                String.class, campaign)).contains("Launch");

        reminder.remindDue(); // the next pass finds the reminder already written
        assertThat(reminders(campaign)).isEqualTo(1);
    }

    @Test
    void noReminderBeforeDay3() {
        long campaign = campaignWithDeadlineIn("4 days"); // day 1

        reminder.remindDue();

        assertThat(reminders(campaign)).isZero();
    }

    @Test
    void noReminderOnceTheDeadlineHasPassed() {
        long campaign = campaignWithDeadlineIn("-1 hour"); // Timer C's business, not a reminder

        reminder.remindDue();

        assertThat(reminders(campaign)).isZero();
    }

    @Test
    void noReminderWhenTheBrandAlreadyDecided() {
        long campaign = campaignWithDeadlineIn("1 day");
        jdbc.update("UPDATE campaign SET proof_review_deadline = NULL WHERE id = ?", campaign); // a decision clears it

        reminder.remindDue();

        assertThat(reminders(campaign)).isZero();
    }

    @Test
    void aDecisionHoldingTheCampaignLockPreventsAStaleReminder() {
        long campaign = campaignWithDeadlineIn("1 day");

        transaction.executeWithoutResult(status -> {
            jdbc.update("UPDATE campaign SET proof_review_deadline = NULL WHERE id = ?", campaign);
            CompletableFuture.supplyAsync(reminder::remindDue).orTimeout(5, TimeUnit.SECONDS).join();
            assertThat(reminders(campaign)).isZero();
        });
        reminder.remindDue();
        assertThat(reminders(campaign)).isZero();
    }

    @Test
    void aNewReviewRoundAfterCorrectionsIsRemindedAgain() {
        long campaign = campaignWithDeadlineIn("1 day");
        jdbc.update("""
                INSERT INTO notification (user_id, campaign_id, type, message, created_at)
                VALUES (?, ?, 'PROOF_REVIEW_REMINDER', 'old round', now() - interval '10 days')
                """, brand, campaign);

        reminder.remindDue();

        assertThat(reminders(campaign)).isEqualTo(2); // the old one and the one for this round
    }

    private int reminders(long campaign) {
        return jdbc.queryForObject("""
                SELECT count(*) FROM notification
                WHERE campaign_id = ? AND type = 'PROOF_REVIEW_REMINDER' AND user_id = ?
                """, Integer.class, campaign, brand);
    }

    private long campaignWithDeadlineIn(String interval) {
        return jdbc.queryForObject("""
                INSERT INTO campaign (brand_id, creator_id, name, status, price_offered_cents,
                    start_date, last_posting_date, proof_review_deadline)
                VALUES (?, ?, 'Launch', 'PROOF_SUBMITTED', 6000, current_date, current_date + 7,
                    now() + ?::interval) RETURNING id
                """, Long.class, brand, creator, interval);
    }

    private long user(String role) {
        return jdbc.queryForObject("""
                INSERT INTO app_user (email, password_hash, role) VALUES (?, 'test-only', ?) RETURNING id
                """, Long.class, UUID.randomUUID() + "@example.com", role);
    }
}
