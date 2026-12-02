package com.flavors.db;

import static org.assertj.core.api.Assertions.assertThat;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;

class NotificationEmailMigrationIT {

    @Test
    void preservesReadStateAndQuarantinesOnlyLegacyAttemptedPendingEmail() {
        try (var postgres = new PostgreSQLContainer("postgres:17-alpine")) {
            postgres.start();
            var source = new DriverManagerDataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
            var jdbc = new JdbcTemplate(source);
            Flyway.configure().dataSource(source).target("22").load().migrate();
            long user = jdbc.queryForObject("""
                    INSERT INTO app_user (email, password_hash, role)
                    VALUES ('migration@example.com', 'test', 'CREATOR') RETURNING id
                    """, Long.class);
            jdbc.update("""
                    INSERT INTO notification (user_id, type, message, read_at)
                    VALUES (?, 'HISTORY', 'Old notice', now())
                    """, user);
            Flyway.configure().dataSource(source).target("23").load().migrate();
            jdbc.update("""
                    INSERT INTO notification (user_id, type, message, email_attempts)
                    VALUES (?, 'ATTEMPTED', 'May have been delivered', 1), (?, 'NEW', 'Ready to send', 0)
                    """, user, user);

            assertThat(Flyway.configure().dataSource(source).target("23.1").load().migrate().migrationsExecuted)
                    .isEqualTo(1);
            assertThat(jdbc.queryForList("SELECT email_status FROM notification ORDER BY id", String.class))
                    .containsExactly("SKIPPED", "UNRESOLVED", "PENDING");
            assertThat(jdbc.queryForObject("SELECT read_at IS NOT NULL FROM notification WHERE type = 'HISTORY'",
                    Boolean.class)).isTrue();
        }
    }
}
