package com.flavors.notification;

import java.util.List;
import java.util.Locale;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Emails every notification whose email is due and retries the ones that fail (FR-F18.1, EX-F18.1.1).
 * It works on the table, so it covers notifications written by any service. The in-app notification is already
 * stored, so a failing provider never hides it. Rows are locked with SKIP LOCKED, so two instances never send
 * the same email.
 */
@Component
class NotificationEmailDispatcher {

    private static final Logger log = LoggerFactory.getLogger(NotificationEmailDispatcher.class);
    private static final int BATCH_SIZE = 20;
    private static final long MAX_DELAY_SECONDS = 3600;

    record Due(long id, Long campaignId, String message, int attempts, String email, String role) {
    }

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final NotificationEmailSender sender;
    private final String baseUrl;
    private final int maxAttempts;
    private final int retryDelaySeconds;

    NotificationEmailDispatcher(JdbcTemplate jdbc, PlatformTransactionManager transactionManager,
                                NotificationEmailSender sender,
                                @Value("${flavors.app.base-url}") String baseUrl,
                                @Value("${flavors.notification.email.max-attempts:8}") int maxAttempts,
                                @Value("${flavors.notification.email.retry-delay-seconds:60}") int retryDelaySeconds) {
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(transactionManager);
        this.sender = sender;
        this.baseUrl = baseUrl;
        this.maxAttempts = maxAttempts;
        this.retryDelaySeconds = retryDelaySeconds;
    }

    /** One pass over the emails that are due now. */
    void dispatchDue() {
        transaction.executeWithoutResult(status -> {
            List<Due> due = jdbc.query("""
                    SELECT n.id, n.campaign_id, n.message, n.email_attempts, u.email, u.role
                    FROM notification n
                    JOIN app_user u ON u.id = n.user_id
                    WHERE n.email_status = 'PENDING' AND n.email_next_attempt_at <= now()
                    ORDER BY n.email_next_attempt_at, n.id
                    LIMIT ?
                    FOR UPDATE OF n SKIP LOCKED
                    """,
                    (rs, row) -> new Due(rs.getLong("id"), rs.getObject("campaign_id", Long.class),
                            rs.getString("message"), rs.getInt("email_attempts"), rs.getString("email"),
                            rs.getString("role")),
                    BATCH_SIZE);
            due.forEach(this::deliver);
        });
    }

    private void deliver(Due due) {
        try {
            sender.send(due.email(), subject(due.message()), body(due));
            jdbc.update("""
                    UPDATE notification
                    SET email_status = 'SENT', email_sent_at = now(), email_attempts = email_attempts + 1
                    WHERE id = ?
                    """, due.id());
        } catch (RuntimeException failure) {
            int attempts = due.attempts() + 1;
            // The address is not logged: it is personal data.
            log.warn("Email for notification {} failed (attempt {} of {}): {}", due.id(), attempts, maxAttempts,
                    failure.toString());
            if (attempts >= maxAttempts) {
                jdbc.update("UPDATE notification SET email_status = 'FAILED', email_attempts = ? WHERE id = ?",
                        attempts, due.id());
            } else {
                jdbc.update("""
                        UPDATE notification
                        SET email_attempts = ?, email_next_attempt_at = now() + (? * interval '1 second')
                        WHERE id = ?
                        """, attempts, retryDelay(attempts), due.id());
            }
        }
    }

    /** Doubles after each failure: 1, 2, 4... times the base delay, never more than an hour. */
    long retryDelay(int attempts) {
        return Math.min((long) retryDelaySeconds << Math.min(attempts - 1, 20), MAX_DELAY_SECONDS);
    }

    static String subject(String message) {
        String text = "Flavors: " + message;
        return text.length() > 120 ? text.substring(0, 117) + "..." : text;
    }

    private String body(Due due) {
        String link = link(baseUrl, due.role(), due.campaignId());
        return due.message()
                + (link == null ? "" : "\n\nOpen the campaign: " + link)
                + "\n\nYou are receiving this because of activity on your Flavors account.";
    }

    /** The campaign page for the user's role (FR-F18.3); null when the event has no campaign. */
    static String link(String baseUrl, String role, Long campaignId) {
        if (campaignId == null || !("BRAND".equals(role) || "CREATOR".equals(role))) {
            return null;
        }
        return baseUrl.replaceAll("/+$", "") + "/" + role.toLowerCase(Locale.ROOT) + "/campaigns/" + campaignId;
    }
}
