package com.flavors.db;

import static org.assertj.core.api.Assertions.assertThat;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;

class CounterOfferResponseWindowsMigrationIT {

    @Test
    void preservesExistingCounterOfferCutoffAndEarlierPaymentPhases() {
        try (var postgres = new PostgreSQLContainer("postgres:17-alpine")) {
            postgres.start();
            var source = new DriverManagerDataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
            Flyway.configure().dataSource(source).target("22").load().migrate();
            var jdbc = new JdbcTemplate(source);
            long brand = user(jdbc, "BRAND");
            long creator = user(jdbc, "CREATOR");
            jdbc.update("INSERT INTO brand (user_id, business_name, contact_person, phone) VALUES (?, 'B', 'C', '1')", brand);
            jdbc.update("INSERT INTO creator_profile (user_id, display_name, food_category, location, price_min_cents, "
                    + "price_max_cents) VALUES (?, 'C', 'Food', 'Beirut', 0, 0)", creator);
            long countered = campaign(jdbc, brand, creator, "COUNTERED");
            long payable = campaign(jdbc, brand, creator, "AWAITING_PAYMENT");
            long active = campaign(jdbc, brand, creator, "ACTIVE");
            long declined = campaign(jdbc, brand, creator, "DECLINED");
            jdbc.update("""
                    INSERT INTO counter_offer (campaign_id, price_cents, deliverables)
                    VALUES (?, 25000, '[]'::jsonb)
                    """, countered);
            jdbc.update("""
                    UPDATE campaign SET agreed_price_cents = 20000, accepted_at = now(),
                        payment_deadline = now() + interval '72 hours'
                    WHERE id = ? OR id = ?
                    """, payable, active);
            var payableBefore = paymentState(jdbc, payable);
            var activeBefore = paymentState(jdbc, active);
            var declinedBefore = paymentState(jdbc, declined);
            var counterBefore = jdbc.queryForMap("SELECT * FROM counter_offer WHERE campaign_id = ?", countered);

            Flyway.configure().dataSource(source).target("25").load().migrate();

            assertThat(paymentState(jdbc, payable)).isEqualTo(payableBefore);
            assertThat(paymentState(jdbc, active)).isEqualTo(activeBefore);
            assertThat(paymentState(jdbc, declined)).isEqualTo(declinedBefore);
            assertThat(jdbc.queryForMap("SELECT * FROM counter_offer WHERE campaign_id = ?", countered))
                    .isEqualTo(counterBefore);
            assertThat(jdbc.queryForMap("""
                    SELECT status, brand_response_deadline = response_deadline AS same_deadline,
                           reconfirmation_deadline FROM campaign WHERE id = ?
                    """, countered)).containsEntry("status", "COUNTERED")
                    .containsEntry("same_deadline", true).containsEntry("reconfirmation_deadline", null);
            String pending = "AWAITING_CREATOR_RECONFIRMATION";
            assertThat(jdbc.update("UPDATE campaign SET status = ? WHERE id = ?", pending, countered))
                    .isEqualTo(1);
            assertThat(jdbc.update("""
                    INSERT INTO offer_campaign_status (campaign_id, brand_id, creator_id, status, campaign_version, changed_at)
                    VALUES (?, ?, ?, ?, 1, now())
                    """, countered, brand, creator, pending)).isEqualTo(1);
        }
    }

    private static java.util.Map<String, Object> paymentState(JdbcTemplate jdbc, long campaign) {
        return jdbc.queryForMap("""
                SELECT status, agreed_price_cents, accepted_at, payment_deadline FROM campaign WHERE id = ?
                """, campaign);
    }

    private static long campaign(JdbcTemplate jdbc, long brand, long creator, String status) {
        return jdbc.queryForObject("""
                INSERT INTO campaign (brand_id, creator_id, name, status, price_offered_cents,
                                      start_date, last_posting_date, response_deadline)
                VALUES (?, ?, 'Campaign', ?, 20000, current_date, current_date + 1, now() + interval '1 day')
                RETURNING id
                """, Long.class, brand, creator, status);
    }

    private static long user(JdbcTemplate jdbc, String role) {
        return jdbc.queryForObject("INSERT INTO app_user (email, password_hash, role) VALUES (?, 'x', ?) RETURNING id",
                Long.class, role + "@test.example", role);
    }
}
