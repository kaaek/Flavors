package com.flavors.db;

import static org.assertj.core.api.Assertions.assertThat;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;

class RefundOperationMigrationIT {

    @Test
    void upgradesPopulatedV19WithoutReauthorizingEarlierRefunds() {
        try (var postgres = new PostgreSQLContainer("postgres:17-alpine")) {
            postgres.start();
            var source = new DriverManagerDataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
            Flyway.configure().dataSource(source).target("19").load().migrate();
            var jdbc = new JdbcTemplate(source);
            long brand = user(jdbc, "BRAND");
            long creator = user(jdbc, "CREATOR");
            jdbc.update("INSERT INTO brand (user_id, business_name, contact_person, phone) VALUES (?, 'B', 'C', '1')", brand);
            jdbc.update("INSERT INTO creator_profile (user_id, display_name, food_category, location, price_min_cents, "
                    + "price_max_cents) VALUES (?, 'C', 'Food', 'Beirut', 0, 0)", creator);

            long removed = campaign(jdbc, brand, creator);
            long refundedEscrow = escrow(jdbc, removed, creator, "REFUNDED", 20000);
            long legacyRefund = transaction(jdbc, refundedEscrow, "REFUND", "legacy-refund");
            long disputed = campaign(jdbc, brand, creator);
            long frozenEscrow = escrow(jdbc, disputed, creator, "FROZEN", 0);
            long charge = transaction(jdbc, frozenEscrow, "CHARGE", "disputed-charge");
            long dispute = jdbc.queryForObject("INSERT INTO dispute (campaign_id, origin, evidence_deadline) "
                    + "VALUES (?, 'REJECTION', now() + interval '3 days') RETURNING id", Long.class, disputed);
            long pending = jdbc.queryForObject("""
                    INSERT INTO escrow_refund_operation (escrow_id, charge_transaction_id, dispute_id, reason,
                        amount_cents, operation_key, authorized_at, updated_at)
                    VALUES (?, ?, ?, 'DISPUTE_REMAINDER', 20000, ?, now(), now()) RETURNING id
                    """, Long.class, frozenEscrow, charge, dispute, "escrow-refund:" + charge);

            assertThat(Flyway.configure().dataSource(source).target("20").load().migrate().migrationsExecuted)
                    .isEqualTo(1);

            assertThat(jdbc.queryForMap("SELECT status, amount_cents FROM payment_transaction WHERE id = ?", legacyRefund))
                    .containsEntry("status", "SUCCEEDED").containsEntry("amount_cents", 20_000L);
            assertThat(jdbc.queryForMap("SELECT status, refunded_cents FROM escrow_payment WHERE id = ?", refundedEscrow))
                    .containsEntry("status", "REFUNDED").containsEntry("refunded_cents", 20_000L);
            assertThat(jdbc.queryForList("SELECT id, status, operation_key, correlation_id, stuck_alerted_at "
                    + "FROM escrow_refund_operation"))
                    .singleElement().satisfies(row -> assertThat(row).containsEntry("id", pending)
                            .containsEntry("status", "AUTHORIZED").containsEntry("operation_key", "escrow-refund:" + charge)
                            .containsEntry("correlation_id", null).containsEntry("stuck_alerted_at", null));

            // EEC-110: the later migrations still apply on the populated V20 database and leave its refunds alone.
            assertThat(Flyway.configure().dataSource(source).load().migrate().migrationsExecuted).isPositive();
            assertThat(jdbc.queryForMap("SELECT status, operation_key FROM escrow_refund_operation WHERE id = ?", pending))
                    .containsEntry("status", "AUTHORIZED").containsEntry("operation_key", "escrow-refund:" + charge);
        }
    }

    private static long user(JdbcTemplate jdbc, String role) {
        return jdbc.queryForObject("INSERT INTO app_user (email, password_hash, role) VALUES (?, 'x', ?) RETURNING id",
                Long.class, role + "@test.example", role);
    }

    private static long campaign(JdbcTemplate jdbc, long brand, long creator) {
        return jdbc.queryForObject("""
                INSERT INTO campaign (brand_id, creator_id, name, status, price_offered_cents, start_date, last_posting_date)
                VALUES (?, ?, 'History', 'ACTIVE', 20000, current_date, current_date + 1) RETURNING id
                """, Long.class, brand, creator);
    }

    private static long escrow(JdbcTemplate jdbc, long campaign, long creator, String status, long refunded) {
        return jdbc.queryForObject("""
                INSERT INTO escrow_payment (campaign_id, creator_id, amount_cents, provider, status, held_at, refunded_cents)
                VALUES (?, ?, 20000, 'DEMO', ?, now(), ?) RETURNING id
                """, Long.class, campaign, creator, status, refunded);
    }

    private static long transaction(JdbcTemplate jdbc, long escrow, String type, String reference) {
        return jdbc.queryForObject("""
                INSERT INTO payment_transaction (escrow_id, type, status, amount_cents, provider_ref)
                VALUES (?, ?, 'SUCCEEDED', 20000, ?) RETURNING id
                """, Long.class, escrow, type, reference);
    }
}
