package com.flavors;

import com.flavors.platform.security.Role;
import com.flavors.exception.DuplicateEmailException;
import com.flavors.exception.IdentityUnavailableException;
import com.flavors.service.IdentityClient;
import java.util.ArrayList;
import java.util.List;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Stands in for the identity service in tests that register users. Like the real one it writes {@code app_user}
 * on its own connection (committed at once, outside the registration's transaction), so the registration
 * flow is tested as it runs: pending account, profile in a local transaction, activate, or delete on failure.
 * The real client is tested against a stub HTTP server in RestIdentityClientTest, and the real identity
 * service in services/identity.
 */
@TestConfiguration(proxyBeanMethods = false)
public class FakeIdentityConfiguration {

    @Bean
    @Primary
    public FakeIdentity fakeIdentity(JdbcTemplate jdbc) {
        return new FakeIdentity(jdbc);
    }

    public static class FakeIdentity implements IdentityClient {

        private final JdbcTemplate jdbc;
        private final PasswordEncoder encoder = PasswordEncoderFactories.createDelegatingPasswordEncoder();
        public final List<Long> deleted = new ArrayList<>();
        /** How many of the next activate calls fail, like identity being down at the last step. */
        public volatile int activationFailures;
        /** When true, a failing activate call still takes effect at identity: the answer is lost, as in a timeout. */
        public volatile boolean failureLosesAnswerOnly;
        public boolean suspendOnActivation;
        public boolean pendingDeleteUnavailable;
        public int activationAttempts;
        public long lastCreatedId;

        FakeIdentity(JdbcTemplate jdbc) {
            this.jdbc = jdbc;
        }

        @Override
        public CreatedUser createPending(String email, String password, Role role) {
            Integer taken = jdbc.queryForObject("SELECT count(*) FROM app_user WHERE lower(email) = lower(?)",
                    Integer.class, email);
            if (taken != null && taken > 0) {
                throw new DuplicateEmailException();
            }
            Long id = jdbc.queryForObject("""
                    INSERT INTO app_user (email, password_hash, role, status)
                    VALUES (?, ?, ?, 'PENDING_PROFILE') RETURNING id
                    """, Long.class, email, encoder.encode(password), role.name());
            lastCreatedId = id;
            return new CreatedUser(id, email, role);
        }

        @Override
        public void activate(long userId) {
            activationAttempts++;
            if (TransactionSynchronizationManager.isActualTransactionActive()
                    || !Boolean.TRUE.equals(jdbc.queryForObject("""
                        SELECT EXISTS (SELECT 1 FROM creator_profile WHERE user_id = ?)
                        """, Boolean.class, userId))) {
                throw new AssertionError("Activation requires a committed creator profile");
            }
            boolean fail = activationFailures > 0;
            if (suspendOnActivation) {
                jdbc.update("UPDATE app_user SET status = 'SUSPENDED' WHERE id = ?", userId);
            }
            if (fail) {
                activationFailures--;
            }
            if (!fail || failureLosesAnswerOnly) {
                jdbc.update("UPDATE app_user SET status = 'ACTIVE' WHERE id = ? AND status = 'PENDING_PROFILE'",
                        userId);
            }
            if (fail) {
                throw new IdentityUnavailableException("Activation failed", null);
            }
        }

        @Override
        public void deletePending(long userId) {
            deleted.add(userId);
            if (!pendingDeleteUnavailable) {
                jdbc.update("DELETE FROM app_user WHERE id = ? AND status = 'PENDING_PROFILE'", userId);
            }
        }
    }
}
