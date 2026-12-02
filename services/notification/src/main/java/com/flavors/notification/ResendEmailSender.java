package com.flavors.notification;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

/** Staging and production: email over HTTPS with Resend, the same settings as identity's password-reset mail. */
@Component
@ConditionalOnProperty(prefix = "flavors.mail", name = "provider", havingValue = "resend")
class ResendEmailSender implements NotificationEmailSender {

    private final RestClient http;

    ResendEmailSender(@Value("${RESEND_API_KEY:}") String apiKey, @Value("${flavors.mail.resend-url}") String resendUrl,
                      @Value("${flavors.notification.email.namespace}") String namespace) {
        if (apiKey.isBlank()) {
            throw new IllegalStateException("RESEND_API_KEY is required when FLAVORS_MAIL_PROVIDER=resend");
        }
        if (!"https://api.resend.com".equals(resendUrl)
                && !("http://fake-email:18089".equals(resendUrl) && "eec59-disposable-fake".equals(apiKey))) {
            throw new IllegalArgumentException("Custom Resend URLs are only supported by the disposable email fixture");
        }
        if ("https://api.resend.com".equals(resendUrl) && "local".equals(namespace)) {
            throw new IllegalStateException("Configure a distinct FLAVORS_NOTIFICATION_EMAIL_NAMESPACE for Resend");
        }
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(client);
        factory.setReadTimeout(Duration.ofSeconds(15));
        this.http = RestClient.builder().requestFactory(factory).baseUrl(resendUrl)
                .defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer " + apiKey).build();
    }

    @Override
    public void send(Delivery delivery) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("from", delivery.from());
        payload.put("to", List.of(delivery.to()));
        payload.put("subject", delivery.subject());
        payload.put("text", delivery.text());
        try {
            http.post().uri("/emails")
                    .header("Idempotency-Key", delivery.key())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload)
                    .retrieve().toBodilessEntity();
        } catch (RestClientResponseException failure) {
            int status = failure.getStatusCode().value();
            if (status == 400 || status == 401 || status == 403 || status == 422) throw new Rejected();
            throw failure;
        }
    }
}
