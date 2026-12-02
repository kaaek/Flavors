package com.flavors.notification;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/** Looks for reviews past day 3 every five minutes. Tests switch it off and call the reminder themselves. */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(name = "flavors.notification.reminders.scheduling", havingValue = "true", matchIfMissing = true)
class ProofReviewReminderScheduler {

    private static final Logger log = LoggerFactory.getLogger(ProofReviewReminderScheduler.class);

    private final ProofReviewReminder reminder;

    ProofReviewReminderScheduler(ProofReviewReminder reminder) {
        this.reminder = reminder;
    }

    @Scheduled(fixedDelayString = "${flavors.notification.reminders.poll-interval-ms:300000}")
    void run() {
        try {
            reminder.remindDue();
        } catch (RuntimeException e) {
            log.error("Proof review reminder pass failed; the next pass retries", e);
        }
    }
}