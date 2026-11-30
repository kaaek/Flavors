package com.flavors.notification;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

/** Staging and production: email over HTTPS with Resend, the same settings as identity's password-reset mail. */
@Component
@ConditionalOnProperty(prefix = "flavors.mail", name = "provider", havingValue = "resend")
class ResendEmailSender implements NotificationEmailSender {

    private final RestClient http;
    private final String from;

    ResendEmailSender(@Value("${RESEND_API_KEY:}") String apiKey, @Value("${flavors.mail.from}") String from) {
        if (apiKey.isBlank()) {
            throw new IllegalStateException("RESEND_API_KEY is required when FLAVORS_MAIL_PROVIDER=resend");
        }
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(client);
        factory.setReadTimeout(Duration.ofSeconds(15));
        this.from = from;
        this.http = RestClient.builder().requestFactory(factory).baseUrl("https://api.resend.com")
                .defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer " + apiKey).build();
    }

    @Override
    public void send(String to, String subject, String text) {
        http.post().uri("/emails")
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("from", from, "to", List.of(to), "subject", subject, "text", text))
                .retrieve()
                .toBodilessEntity();
    }
}