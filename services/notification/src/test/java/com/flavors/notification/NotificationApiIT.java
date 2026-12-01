package com.flavors.notification;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.flavors.platform.security.CurrentUser;
import com.flavors.platform.security.Role;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import jakarta.servlet.http.Cookie;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

/** The bell's API (UC-F18.1, FR-F18.3, EX-F18.1.2): a user reads only their own notifications. */
@SpringBootTest
@AutoConfigureMockMvc
@Import(NotificationIT.Containers.class)
class NotificationApiIT {

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;

    @Test
    void aNotificationCreatedWhileLoggedOutIsThereAtTheNextLoginNewestFirst() throws Exception {
        long karim = user("BRAND");
        long other = user("CREATOR");
        notification(karim, "CAMPAIGN_REQUEST", "older", "2 hours");
        notification(karim, "CAMPAIGN_ACCEPTED", "newer", "1 hour");
        notification(other, "CAMPAIGN_REQUEST", "not for Karim", "1 hour");

        mvc.perform(get("/api/notifications").with(login(karim, Role.BRAND)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].message").value("newer"))
                .andExpect(jsonPath("$[0].type").value("CAMPAIGN_ACCEPTED"))
                .andExpect(jsonPath("$[0].read").value(false))
                .andExpect(jsonPath("$[1].message").value("older"));
    }

    @Test
    void unreadCountDropsWhenOneIsMarkedRead() throws Exception {
        long user = user("CREATOR");
        long first = notification(user, "CAMPAIGN_REQUEST", "one", "2 hours");
        notification(user, "CAMPAIGN_REQUEST", "two", "1 hour");

        mvc.perform(get("/api/notifications/unread-count").with(login(user, Role.CREATOR)))
                .andExpect(jsonPath("$.count").value(2));

        mvc.perform(spaPost("/api/notifications/" + first + "/read").with(login(user, Role.CREATOR)))
                .andExpect(status().isNoContent());

        mvc.perform(get("/api/notifications/unread-count").with(login(user, Role.CREATOR)))
                .andExpect(jsonPath("$.count").value(1));
    }

    @Test
    void markAllReadClearsTheCount() throws Exception {
        long user = user("BRAND");
        notification(user, "ESCROW_HELD", "one", "2 hours");
        notification(user, "ESCROW_HELD", "two", "1 hour");

        mvc.perform(spaPost("/api/notifications/read-all").with(login(user, Role.BRAND)))
                .andExpect(status().isNoContent());

        mvc.perform(get("/api/notifications/unread-count").with(login(user, Role.BRAND)))
                .andExpect(jsonPath("$.count").value(0));
    }

    @Test
    void anotherUsersNotificationIsNotFound() throws Exception {
        long owner = user("BRAND");
        long intruder = user("CREATOR");
        long id = notification(owner, "ESCROW_HELD", "private", "1 hour");

        mvc.perform(spaPost("/api/notifications/" + id + "/read").with(login(intruder, Role.CREATOR)))
                .andExpect(status().isNotFound());
    }

    @Test
    void anonymousCallersAreRefused() throws Exception {
        mvc.perform(get("/api/notifications")).andExpect(status().isUnauthorized());
    }

    private static MockHttpServletRequestBuilder spaPost(String path) {
        return post(path).cookie(new Cookie("XSRF-TOKEN", "token")).header("X-XSRF-TOKEN", "token");
    }

    private RequestPostProcessor login(long userId, Role role) {
        var user = new CurrentUser(userId, null, role, false);
        return authentication(new UsernamePasswordAuthenticationToken(user, null, user.authorities()));
    }

    private long user(String role) {
        return jdbc.queryForObject("""
                INSERT INTO app_user (email, password_hash, role) VALUES (?, 'test-only', ?) RETURNING id
                """, Long.class, UUID.randomUUID() + "@example.com", role);
    }

    /** Created {@code age} ago, so "newest first" never depends on the clocks of the test and the database. */
    private long notification(long userId, String type, String message, String age) {
        return jdbc.queryForObject("""
                INSERT INTO notification (user_id, type, message, created_at)
                VALUES (?, ?, ?, now() - ?::interval) RETURNING id
                """, Long.class, userId, type, message, age);
    }
}