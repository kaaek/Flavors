package com.flavors.notification;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;

/** Emails for notifications (UC-F18.1): TC-F18.1.1 (email half), TC-F18.1.2 and EX-F18.1.3. */
@SpringBootTest
@Import({NotificationIT.Containers.class, NotificationEmailIT.FakeProvider.class})
class NotificationEmailIT {

    record Mail(String to, String subject, String text) {
    }

    /** Records the emails and can be told to fail, like a provider that is down. */
    static class FakeEmailSender implements NotificationEmailSender {
        final List<Mail> sent = new CopyOnWriteArrayList<>();
        volatile boolean failing;

        @Override
        public void send(String to, String subject, String text) {
            if (failing) {
                throw new IllegalStateException("provider is down");
            }
            sent.add(new Mail(to, subject, text));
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