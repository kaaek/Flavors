package com.flavors.creator;

import static org.assertj.core.api.Assertions.assertThat;

import com.flavors.TestcontainersConfiguration;
import com.flavors.service.impl.SocialRefreshJob;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

@Import(TestcontainersConfiguration.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class CreatorApplicationIT {

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    ObjectProvider<SocialRefreshJob> socialRefreshJob;

    @LocalServerPort
    int port;

    @Test
    void refreshJobIsDisabledBeforeCutoverUnlessExplicitlyEnabled() {
        assertThat(socialRefreshJob.getIfAvailable()).isNull();
    }

    @Test
    void startsAgainstTheMergedSchemaAndServesHealthProbes() throws Exception {
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM information_schema.tables
                WHERE table_schema = 'public'
                    AND table_name IN ('creator_profile', 'social_account', 'social_post_metric', 'portfolio_feature')
                """, Long.class)).isEqualTo(4L);

        try (HttpClient client = HttpClient.newHttpClient()) {
            assertHealthy(client, "/actuator/health/liveness");
            assertHealthy(client, "/actuator/health/readiness");
            assertThat(get(client, "/api/creator/status").statusCode()).isEqualTo(401);
        }
    }

    @Test
    void anonymousRequestForAnUnknownStorefrontIsNotFoundNotUnauthorized() throws Exception {
        try (HttpClient client = HttpClient.newHttpClient()) {
            HttpResponse<String> response = get(client, "/api/public/storefronts/no-such-creator");
            assertThat(response.statusCode()).isEqualTo(404);
            assertThat(get(client, "/api/public/storefronts/Not%20A%20Slug").statusCode()).isEqualTo(404);
        }
    }

    private void assertHealthy(HttpClient client, String path) throws Exception {
        HttpResponse<String> response = get(client, path);
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains("\"status\":\"UP\"");
    }

    private HttpResponse<String> get(HttpClient client, String path) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }
}
