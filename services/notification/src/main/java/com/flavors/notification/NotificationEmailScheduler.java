package com.flavors.notification;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/** Runs the email dispatcher every few seconds. Tests switch it off and call the dispatcher themselves. */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(name = "flavors.notification.email.scheduling", havingValue = "true", matchIfMissing = true)
class NotificationEmailScheduler {

    private static final Logger log = LoggerFactory.getLogger(NotificationEmailScheduler.class);

    private final NotificationEmailDispatcher dispatcher;

    NotificationEmailScheduler(NotificationEmailDispatcher dispatcher) {
        this.dispatcher = dispatcher;
    }

    @Scheduled(fixedDelayString = "${flavors.notification.email.poll-interval-ms:5000}")
    void run() {
        try {
            dispatcher.dispatchDue();
        } catch (RuntimeException e) {
            log.error("Email dispatch pass failed; the next pass retries", e);
        }
    }
}