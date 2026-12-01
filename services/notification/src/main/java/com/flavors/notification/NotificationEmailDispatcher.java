package com.flavors.notification;

import java.util.List;
import java.net.URI;
import java.util.Locale;
import java.util.UUID;
import com.flavors.notification.NotificationEmailSender.Delivery;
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
 * stored, so a failing provider never hides it. A committed lease covers one delivery at a time.
 */
@Component
class NotificationEmailDispatcher {

    private static final Logger log = LoggerFactory.getLogger(NotificationEmailDispatcher.class);
    private static final int BATCH_SIZE = 20;
    private static final long MAX_DELAY_SECONDS = 3600;

    private record Due(long id, Long campaignId, String type, String message, int attempts, String email, String role,
                       boolean ambiguous, String key, String from, String to, String subject, String body) {
    }

    private record Claim(long id, UUID token, int attempts, boolean previouslyAmbiguous, Delivery delivery) {
    }

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final NotificationEmailSender sender;
    private final String baseUrl;
    private final String from;
    private final String namespace;
    private final int maxAttempts;
    private final int retryDelaySeconds;

    NotificationEmailDispatcher(JdbcTemplate jdbc, PlatformTransactionManager transactionManager,
                                NotificationEmailSender sender,
                                @Value("${flavors.app.base-url}") String baseUrl,
                                @Value("${flavors.mail.from}") String from,
                                @Value("${flavors.notification.email.namespace}") String namespace,
                                @Value("${flavors.notification.email.max-attempts:8}") int maxAttempts,
                                @Value("${flavors.notification.email.retry-delay-seconds:60}") int retryDelaySeconds) {
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(transactionManager);
        this.sender = sender;
        URI uri = URI.create(baseUrl);
        if (!("https".equals(uri.getScheme()) || "http".equals(uri.getScheme())) || uri.getHost() == null
                || uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null) {
            throw new IllegalArgumentException("FLAVORS_APP_BASE_URL must be a public HTTP(S) application URL");
        }
        if (!namespace.matches("[a-zA-Z0-9_-]{1,80}")) {
            throw new IllegalArgumentException("FLAVORS_NOTIFICATION_EMAIL_NAMESPACE must contain 1 to 80 letters, digits, underscores or hyphens");
        }
        this.baseUrl = baseUrl;
        this.from = from;
        this.namespace = namespace;
        this.maxAttempts = maxAttempts;
        this.retryDelaySeconds = retryDelaySeconds;
    }

    /** Claim one row at a time so a lease never expires while waiting behind a batch of HTTP calls. */
    void dispatchDue() {
        transaction.executeWithoutResult(status -> closeExhaustedDeliveries());
        for (int i = 0; i < BATCH_SIZE; i++) {
            Claim claim = transaction.execute(status -> claimDue());
            if (claim == null) return;
            deliver(claim);
        }
    }

    private void closeExhaustedDeliveries() {
        jdbc.update("""
                WITH exhausted AS (
                    SELECT id FROM notification
                    WHERE email_status = 'PENDING' AND email_next_attempt_at <= now()
                        AND (email_lease_until IS NULL OR email_lease_until <= now())
                        AND (email_attempts >= ? OR email_first_attempt_at <= now() - interval '23 hours')
                    ORDER BY email_next_attempt_at, id LIMIT ? FOR UPDATE SKIP LOCKED
                )
                UPDATE notification n
                SET email_status = CASE WHEN n.email_ambiguous THEN 'UNRESOLVED' ELSE 'FAILED' END,
                    email_lease_token = NULL, email_lease_until = NULL, email_delivery_payload = NULL
                FROM exhausted WHERE n.id = exhausted.id
                """, maxAttempts, BATCH_SIZE);
    }

    private Claim claimDue() {
        // The 23-hour cutoff leaves a buffer below Resend's 24-hour key retention.
        List<Due> rows = jdbc.query("""
                SELECT n.id, n.campaign_id, n.type, n.message, n.email_attempts, u.email, u.role, n.email_ambiguous,
                    n.email_delivery_key, n.email_delivery_payload->>'from', n.email_delivery_payload->>'to',
                    n.email_delivery_payload->>'subject', n.email_delivery_payload->>'body'
                FROM notification n JOIN app_user u ON u.id = n.user_id
                WHERE n.email_status = 'PENDING' AND n.email_next_attempt_at <= now()
                    AND (n.email_lease_until IS NULL OR n.email_lease_until <= now())
                    AND n.email_attempts < ?
                    AND (n.email_first_attempt_at IS NULL OR n.email_first_attempt_at > now() - interval '23 hours')
                ORDER BY n.email_next_attempt_at, n.id LIMIT 1 FOR UPDATE OF n SKIP LOCKED
                """, (rs, row) -> new Due(rs.getLong(1), rs.getObject(2, Long.class), rs.getString(3),
                        rs.getString(4), rs.getInt(5), rs.getString(6), rs.getString(7), rs.getBoolean(8),
                        rs.getString(9), rs.getString(10), rs.getString(11), rs.getString(12), rs.getString(13)), maxAttempts);
        if (rows.isEmpty()) return null;
        Due due = rows.getFirst();
        Delivery delivery = due.key() == null
                ? new Delivery(namespace + "/notification/" + due.id(), from, due.email(), subject(due.message()), body(due))
                : new Delivery(due.key(), due.from(), due.to(), due.subject(), due.body());
        UUID token = UUID.randomUUID();
        jdbc.update("""
                UPDATE notification SET email_delivery_key = ?,
                    email_delivery_payload = jsonb_build_object('from', CAST(? AS text), 'to', CAST(? AS text),
                        'subject', CAST(? AS text), 'body', CAST(? AS text)),
                    email_first_attempt_at = COALESCE(email_first_attempt_at, now()),
                    email_lease_token = ?, email_lease_until = now() + interval '60 seconds',
                    email_ambiguous = true, email_attempts = email_attempts + 1
                WHERE id = ?
                """, delivery.key(), delivery.from(), delivery.to(), delivery.subject(), delivery.text(), token,
                due.id());
        return new Claim(due.id(), token, due.attempts() + 1, due.ambiguous(), delivery);
    }

    private void deliver(Claim claim) {
        // No transaction or notification row lock is held across provider I/O.
        if (!Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM notification WHERE id = ? AND email_lease_token = ?
                    AND email_lease_until > clock_timestamp() + interval '20 seconds'
                    AND email_first_attempt_at > clock_timestamp() - interval '23 hours')
                """, Boolean.class, claim.id(), claim.token()))) {
            return;
        }
        boolean ambiguous = claim.previouslyAmbiguous();
        boolean sent = false;
        try {
            sender.send(claim.delivery());
            sent = true;
        } catch (NotificationEmailSender.Rejected failure) {
            log.warn("Provider rejected notification {} (attempt {})", claim.id(), claim.attempts());
        } catch (RuntimeException failure) {
            ambiguous = true;
            log.warn("Uncertain delivery of notification {} (attempt {})", claim.id(), claim.attempts());
        }
        boolean uncertain = !sent && ambiguous;
        String state = sent ? "SENT" : claim.attempts() < maxAttempts ? "PENDING" : uncertain ? "UNRESOLVED" : "FAILED";
        boolean finalized = Boolean.TRUE.equals(transaction.execute(status -> {
            // Recheck wall-clock expiry after taking the lock, including when mark-read was updating the row.
            List<Long> leased = jdbc.queryForList("""
                    SELECT id FROM notification WHERE id = ? AND email_lease_token = ? FOR UPDATE
                    """, Long.class, claim.id(), claim.token());
            return !leased.isEmpty() && jdbc.update("""
                    UPDATE notification SET email_status = ?, email_ambiguous = ?,
                        email_sent_at = CASE WHEN ? THEN clock_timestamp() ELSE email_sent_at END,
                        email_next_attempt_at = clock_timestamp() + (? * interval '1 second'),
                        email_lease_token = NULL, email_lease_until = NULL,
                        email_delivery_payload = CASE WHEN ? THEN NULL ELSE email_delivery_payload END
                    WHERE id = ? AND email_lease_token = ? AND email_lease_until > clock_timestamp()
                    """, state, uncertain, state.equals("SENT"), retryDelay(claim.attempts()),
                    !state.equals("PENDING"), claim.id(), claim.token()) == 1;
        }));
        if (finalized && state.equals("UNRESOLVED")) {
            log.warn("Notification {} requires email reconciliation", claim.id());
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
        String link = "CREATOR".equals(due.role()) && due.campaignId() == null
                && ("CREATOR_APPROVED".equals(due.type()) || "CREATOR_REJECTED".equals(due.type()))
                ? baseUrl.replaceAll("/+$", "") + "/creator/status"
                : link(baseUrl, due.role(), due.campaignId());
        return due.message()
                + (link == null ? "" : "\n\nOpen in Flavors: " + link)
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
