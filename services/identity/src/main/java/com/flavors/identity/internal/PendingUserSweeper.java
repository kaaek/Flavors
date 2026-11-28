package com.flavors.identity.internal;

import com.flavors.identity.IdentityProperties;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Removes registrations that were never finished (the profile service crashed between {@code POST /internal/users}
 * and {@code activate}, and its cleanup call failed too). A pending user that already has profile rows cannot be
 * deleted (foreign keys, while the database is still shared); it is left for a human and logged.
 */
@Component
class PendingUserSweeper {

    private static final Logger log = LoggerFactory.getLogger(PendingUserSweeper.class);

    private final JdbcTemplate jdbc;
    private final IdentityProperties properties;
    private final Clock clock;

    PendingUserSweeper(JdbcTemplate jdbc, IdentityProperties properties, Clock clock) {
        this.jdbc = jdbc;
        this.properties = properties;
        this.clock = clock;
    }

    @Scheduled(fixedDelayString = "${flavors.identity.pending.sweep-interval:5m}")
    void sweep() {
        sweep(clock.instant());
    }

    /** @return how many stale pending users were deleted */
    int sweep(Instant now) {
        Instant cutoff = now.minus(properties.pending().ttl());
        List<Long> stale = jdbc.queryForList(
                "SELECT id FROM app_user WHERE status = 'PENDING_PROFILE' AND created_at < ?", Long.class,
                java.sql.Timestamp.from(cutoff));
        int deleted = 0;
        for (Long id : stale) {
            try {
                deleted += jdbc.update("DELETE FROM app_user WHERE id = ? AND status = 'PENDING_PROFILE'", id);
            } catch (DataIntegrityViolationException e) {
                log.warn("Pending user {} is older than {} but already has profile rows; not deleted", id,
                        properties.pending().ttl());
            }
        }
        if (deleted > 0) {
            log.info("Deleted {} unfinished registration(s)", deleted);
        }
        return deleted;
    }
}
