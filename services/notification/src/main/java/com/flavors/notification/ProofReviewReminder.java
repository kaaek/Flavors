package com.flavors.notification;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Day 3 of the proof review (FR-F18.4, TC-F18.1.4): the brand gets one reminder per review period.
 * The campaign keeps its review deadline (day 5) and clears it when the brand decides, so "deadline set and two
 * days away or less" means "still waiting, past day 3". A reminder already written since this period began
 * (deadline minus five days) means it was sent; a new round after corrections starts a new period and is
 * reminded again. The reminder is a normal notification row, so the email dispatcher sends it too.
 */
@Component
class ProofReviewReminder {

    private static final Logger log = LoggerFactory.getLogger(ProofReviewReminder.class);

    /** Arbitrary fixed key: only one instance writes reminders at a time, so none is written twice. */
    private static final long LOCK_KEY = 5_901_803L;

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;

    ProofReviewReminder(JdbcTemplate jdbc, PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(transactionManager);
    }

    /** @return how many reminders were written */
    int remindDue() {
        Integer written = transaction.execute(status -> {
            Boolean locked = jdbc.queryForObject("SELECT pg_try_advisory_xact_lock(?)", Boolean.class, LOCK_KEY);
            if (!Boolean.TRUE.equals(locked)) {
                return 0;
            }
            return jdbc.update("""
                    INSERT INTO notification (user_id, campaign_id, type, message)
                    SELECT c.brand_id, c.id, 'PROOF_REVIEW_REMINDER',
                           'Reminder: the proof for campaign ' || c.name || ' is waiting for your review. '
                           || 'If you do not decide, the payment is released automatically on '
                           || to_char(c.proof_review_deadline AT TIME ZONE 'UTC', 'YYYY-MM-DD') || ' (UTC).'
                    FROM campaign c
                    WHERE c.status = 'PROOF_SUBMITTED'
                      AND c.proof_review_deadline IS NOT NULL
                      AND c.release_authorized_at IS NULL
                      AND c.proof_review_deadline - interval '2 days' <= now()
                      AND c.proof_review_deadline > now()
                      AND NOT EXISTS (
                          SELECT 1 FROM notification n
                          WHERE n.campaign_id = c.id AND n.type = 'PROOF_REVIEW_REMINDER'
                            AND n.created_at > c.proof_review_deadline - interval '5 days')
                    FOR NO KEY UPDATE OF c SKIP LOCKED
                    """);
        });
        int count = written == null ? 0 : written;
        if (count > 0) {
            log.info("Wrote {} proof review reminder(s)", count);
        }
        return count;
    }
}
