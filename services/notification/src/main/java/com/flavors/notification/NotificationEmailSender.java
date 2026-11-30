package com.flavors.notification;

/** Delivers one email. Throws when the provider could not take it, so the dispatcher retries later. */
interface NotificationEmailSender {

    void send(String to, String subject, String text);
}