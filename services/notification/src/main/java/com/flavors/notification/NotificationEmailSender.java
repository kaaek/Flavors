package com.flavors.notification;

interface NotificationEmailSender {
    record Delivery(String key, String from, String to, String subject, String text) {}

    /** The provider definitively rejected this request before accepting a delivery. */
    class Rejected extends RuntimeException {}

    void send(Delivery delivery);
}
