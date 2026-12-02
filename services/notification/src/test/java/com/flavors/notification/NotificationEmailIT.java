package com.flavors.notification;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.flavors.notification.NotificationEmailSender.Delivery;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Emails for notifications (UC-F18.1): TC-F18.1.1 (email half), TC-F18.1.2 and EX-F18.1.3. */
@SpringBootTest
@Import({NotificationIT.Containers.class, NotificationEmailIT.FakeProvider.class})
class NotificationEmailIT {

    record Mail(String to, String subject, String text) {
    }

    /** Records the emails and can be told to fail, like a provider that is down. */
    static class FakeEmailSender implements NotificationEmailSender {
        final List<Mail> sent = new CopyOnWriteArrayList<>();
        final List<Delivery> attempts = new CopyOnWriteArrayList<>();
        Consumer<Delivery> provider = delivery -> {};
        volatile boolean failing;

        @Override
        public void send(Delivery delivery) {
            attempts.add(delivery);
            if (failing) {
                throw new Rejected();
            }
            sent.add(new Mail(delivery.to(), delivery.subject(), delivery.text()));
            provider.accept(delivery);
        }
    }

    @TestConfiguration
    static class FakeProvider {
        @Bean
        @Primary
        FakeEmailSender fakeEmailSender() {
            return new FakeEmailSender();
        }
    }

    @Autowired FakeEmailSender sender;
    @Autowired NotificationEmailDispatcher dispatcher;
    @Autowired JdbcTemplate jdbc;

    @BeforeEach
    void cleanSlate() {
        // Rows from other tests must not fill the batch or be emailed in these tests.
        jdbc.update("UPDATE notification SET email_status = 'SKIPPED' WHERE email_status = 'PENDING'");
        sender.sent.clear();
        sender.attempts.clear();
        sender.provider = delivery -> {};
        sender.failing = false;
    }

    @Test
    void anEventSendsAnEmailToTheUser() { // TC-F18.1.1
        String email = uniqueEmail();
        long karim = user("BRAND", email);
        long id = notification(karim, "Lara accepted your request for campaign Burger Launch.");

        dispatcher.dispatchDue();

        assertThat(sender.sent).singleElement().satisfies(mail -> {
            assertThat(mail.to()).isEqualTo(email);
            assertThat(mail.subject()).contains("Burger Launch");
            assertThat(mail.text()).contains("Lara accepted your request for campaign Burger Launch.");
        });
        assertThat(state(id).get("email_status")).isEqualTo("SENT");
    }

    @Test
    void profileReviewEmailLinksToTheCreatorStatusPage() {
        long creator = user("CREATOR", uniqueEmail());
        jdbc.update("""
                INSERT INTO notification (user_id, type, message)
                VALUES (?, 'CREATOR_APPROVED', 'Your creator profile was approved.'),
                       (?, 'CREATOR_REJECTED', 'Your creator profile was rejected.')
                """, creator, creator);

        dispatcher.dispatchDue();

        assertThat(sender.sent).hasSize(2).allSatisfy(mail -> assertThat(mail.text()).contains("/creator/status"));
    }

    @Test
    void aFailedEmailKeepsTheNotificationAndIsRetriedLater() { // TC-F18.1.2, EX-F18.1.1
        String email = uniqueEmail();
        long id = notification(user("BRAND", email), "Payment is held for campaign Burger Launch.");
        sender.failing = true;

        dispatcher.dispatchDue();

        // The in-app notification is still there and the email waits for its next attempt.
        assertThat(jdbc.queryForObject("SELECT count(*) FROM notification WHERE id = ?", Integer.class, id))
                .isEqualTo(1);
        Map<String, Object> afterFailure = state(id);
        assertThat(afterFailure.get("email_status")).isEqualTo("PENDING");
        assertThat(afterFailure.get("email_attempts")).isEqualTo(1);
        assertThat(afterFailure.get("later")).isEqualTo(true);

        // The provider is back, but the retry is not due yet: nothing is sent.
        sender.failing = false;
        dispatcher.dispatchDue();
        assertThat(sender.sent).isEmpty();

        // Once the retry is due, the email goes out.
        jdbc.update("UPDATE notification SET email_next_attempt_at = now() WHERE id = ?", id);
        dispatcher.dispatchDue();
        assertThat(sender.sent).singleElement().satisfies(mail -> assertThat(mail.to()).isEqualTo(email));
        assertThat(state(id).get("email_status")).isEqualTo("SENT");
    }

    @Test
    void anEmailThatKeepsFailingIsGivenUpButTheNotificationStays() {
        long id = notification(user("CREATOR", uniqueEmail()), "Your request expired for campaign Burger Launch.");
        jdbc.update("UPDATE notification SET email_attempts = 2 WHERE id = ?", id); // the limit in tests is 3
        sender.failing = true;

        dispatcher.dispatchDue();

        assertThat(state(id).get("email_status")).isEqualTo("FAILED");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM notification WHERE id = ?", Integer.class, id))
                .isEqualTo(1);
    }

    @Test
    void severalEventsAtOnceSendOneEmailEach() { // EX-F18.1.3
        String email = uniqueEmail();
        long user = user("CREATOR", email);
        notification(user, "First event for campaign Burger Launch.");
        notification(user, "Second event for campaign Burger Launch.");

        dispatcher.dispatchDue();

        assertThat(sender.sent).hasSize(2).allSatisfy(mail -> assertThat(mail.to()).isEqualTo(email));
    }

    @Test
    void ambiguousRetryKeepsTheOriginalPayloadAndKey() {
        long recipient = user("BRAND", uniqueEmail());
        long id = notification(recipient, "Your campaign was accepted.");
        sender.provider = delivery -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            jdbc.update("UPDATE notification SET read_at = now() WHERE id = ?", id);
            throw new IllegalStateException("Provider accepted the request before the response timed out");
        };
        dispatcher.dispatchDue();
        assertThat(state(id).get("email_status")).isEqualTo("PENDING");

        sender.provider = delivery -> {};
        jdbc.update("UPDATE app_user SET email = ? WHERE id = ?", uniqueEmail(), recipient);
        jdbc.update("UPDATE notification SET email_next_attempt_at = now() WHERE id = ?", id);
        dispatcher.dispatchDue();

        assertThat(sender.attempts).hasSize(2);
        assertThat(sender.attempts.getLast()).isEqualTo(sender.attempts.getFirst());
        assertThat(state(id).get("email_status")).isEqualTo("SENT");
    }

    @Test
    void activeLeaseExcludesASecondDispatchAndAnExpiredLeaseCanBeRecovered() {
        long id = notification(user("BRAND", uniqueEmail()), "Your campaign was accepted.");
        sender.provider = delivery -> {
            CompletableFuture.runAsync(dispatcher::dispatchDue).join();
            assertThat(sender.attempts).hasSize(1);
            jdbc.update("""
                    UPDATE notification SET email_lease_until = now(),
                        email_next_attempt_at = now() + interval '1 hour' WHERE id = ?
                    """, id);
        };
        dispatcher.dispatchDue();

        assertThat(state(id).get("email_status")).isEqualTo("PENDING");
        sender.provider = delivery -> {};
        jdbc.update("UPDATE notification SET email_next_attempt_at = now() WHERE id = ?", id);
        dispatcher.dispatchDue();
        assertThat(sender.attempts).hasSize(2);
        assertThat(sender.attempts.getLast()).isEqualTo(sender.attempts.getFirst());
        assertThat(state(id).get("email_status")).isEqualTo("SENT");
    }

    @Test
    void ambiguousDeliveryBeyondTheSafeWindowRequiresReconciliation() {
        long id = notification(user("BRAND", uniqueEmail()), "Your campaign was accepted.");
        sender.provider = delivery -> { throw new IllegalStateException("Provider response timed out"); };
        dispatcher.dispatchDue();
        jdbc.update("""
                UPDATE notification SET email_next_attempt_at = now(),
                    email_first_attempt_at = now() - interval '24 hours' WHERE id = ?
                """, id);
        long other = notification(user("BRAND", uniqueEmail()), "Independent due notification.");
        sender.provider = delivery -> {};
        dispatcher.dispatchDue();

        assertThat(sender.attempts).hasSize(2)
                .extracting(Delivery::key).doesNotHaveDuplicates();
        assertThat(state(id).get("email_status")).isEqualTo("UNRESOLVED");
        assertThat(state(other).get("email_status")).isEqualTo("SENT");
        assertThat(jdbc.queryForObject("SELECT email_delivery_payload IS NULL FROM notification WHERE id = ?",
                Boolean.class, id)).isTrue();
    }

    @Test
    void aDefinitiveRejectionDoesNotEraseAnEarlierUncertainDelivery() {
        long id = notification(user("BRAND", uniqueEmail()), "Your campaign was accepted.");
        jdbc.update("UPDATE notification SET email_attempts = 1 WHERE id = ?", id);
        sender.provider = delivery -> { throw new IllegalStateException("Provider response timed out"); };
        dispatcher.dispatchDue();
        jdbc.update("UPDATE notification SET email_next_attempt_at = now() WHERE id = ?", id);
        sender.failing = true;
        dispatcher.dispatchDue();

        assertThat(state(id).get("email_status")).isEqualTo("UNRESOLVED");
    }

    @Test
    void aFailedFinalizationLeavesARecoverableClaim() {
        long id = notification(user("BRAND", uniqueEmail()), "Your campaign was accepted.");
        jdbc.execute("""
                CREATE FUNCTION fail_email_finalization() RETURNS trigger AS $$
                BEGIN
                    RAISE EXCEPTION 'test finalization failure';
                END;
                $$ LANGUAGE plpgsql
                """);
        try {
            jdbc.execute("""
                    CREATE TRIGGER fail_email_finalization BEFORE UPDATE OF email_status ON notification
                    FOR EACH ROW WHEN (NEW.email_status = 'SENT')
                    EXECUTE FUNCTION fail_email_finalization()
                    """);

            assertThatThrownBy(dispatcher::dispatchDue).isInstanceOf(DataAccessException.class);
            assertThat(state(id).get("email_status")).isEqualTo("PENDING");
        } finally {
            jdbc.execute("DROP FUNCTION fail_email_finalization() CASCADE");
        }
        jdbc.update("UPDATE notification SET email_lease_until = now() WHERE id = ?", id);
        dispatcher.dispatchDue();

        assertThat(sender.attempts).hasSize(2);
        assertThat(sender.attempts.getLast()).isEqualTo(sender.attempts.getFirst());
        assertThat(state(id).get("email_status")).isEqualTo("SENT");
    }

    @Test
    void notificationsFromBeforeTheMigrationAreNeverEmailed() {
        long id = notification(user("BRAND", uniqueEmail()), "An old event.");
        jdbc.update("UPDATE notification SET email_status = 'SKIPPED' WHERE id = ?", id);

        dispatcher.dispatchDue();

        assertThat(sender.sent).isEmpty();
    }

    private Map<String, Object> state(long id) {
        return jdbc.queryForMap("""
                SELECT email_status, email_attempts, email_next_attempt_at > now() AS later
                FROM notification WHERE id = ?
                """, id);
    }

    private static String uniqueEmail() {
        return UUID.randomUUID() + "@example.com";
    }

    private long user(String role, String email) {
        return jdbc.queryForObject("""
                INSERT INTO app_user (email, password_hash, role) VALUES (?, 'test-only', ?) RETURNING id
                """, Long.class, email, role);
    }

    private long notification(long userId, String message) {
        return jdbc.queryForObject("""
                INSERT INTO notification (user_id, type, message) VALUES (?, 'TEST_EVENT', ?) RETURNING id
                """, Long.class, userId, message);
    }
}
