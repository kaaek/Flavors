package com.flavors.notification;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** Local development: the email is written to the log instead of being sent. */
@Component
@ConditionalOnProperty(prefix = "flavors.mail", name = "provider", havingValue = "log", matchIfMissing = true)
class LoggingEmailSender implements NotificationEmailSender {

    private static final Logger log = LoggerFactory.getLogger(LoggingEmailSender.class);

    @Override
    public void send(Delivery delivery) {
        log.info("Notification email accepted by local log provider");
    }
}
