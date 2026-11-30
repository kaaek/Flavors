package com.flavors.identity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.contains;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.flavors.TestcontainersConfiguration;
import com.flavors.contracts.events.v1.UserSessionsRevokedV1;
import com.flavors.contracts.events.v1.UserStatusChangedV1;
import com.flavors.entity.AppUser;
import com.flavors.enums.Role;
import com.flavors.enums.UserStatus;
import com.flavors.exception.SuspendedAccountException;
import com.flavors.identity.token.AccessTokens;
import com.flavors.identity.token.RefreshTokens;
import com.flavors.repository.AppUserRepository;
import com.flavors.service.impl.AdminUserService;
import jakarta.servlet.http.Cookie;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionTemplate;

@Import(TestcontainersConfiguration.class)
@SpringBootTest
@AutoConfigureMockMvc
class AdminUserIT {

    private static final String USERS = "/api/admin/users";
    private static final String REASON = "{\"reason\":\"  Repeated policy violations  \"}";
    private static final String PASSWORD = "right-password";

    @Autowired MockMvc mvc;
    @Autowired AppUserRepository users;
    @Autowired PasswordEncoder passwords;
    @Autowired AccessTokens accessTokens;
    @Autowired RefreshTokens refreshTokens;
    @Autowired JdbcTemplate jdbc;
    @Autowired AdminUserService adminUsers;
    @Autowired TransactionTemplate transaction;

    private AppUser admin;
    private AppUser creator;

    @BeforeEach
    void createAccounts() {
        admin = createUser(Role.ADMIN);
        creator = createUser(Role.CREATOR);
    }

    @Test
    void listsAccountsWithTheirRoleAndStatusSortedByEmail() throws Exception {
        String marker = "list-" + UUID.randomUUID();
        AppUser first = createUser(Role.CREATOR, marker + "-a@example.com");
        AppUser second = createUser(Role.BRAND, marker + "-b@example.com");
        AppUser third = createUser(Role.CREATOR, marker + "-c@example.com");
        jdbc.update("UPDATE app_user SET status = 'SUSPENDED' WHERE id = ?", third.getId());

        // Part of the email, any case, with spaces around it.
        list(" " + marker.toUpperCase(Locale.ROOT) + " ")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalItems").value(3))
                .andExpect(jsonPath("$.page").value(0))
                .andExpect(jsonPath("$.size").value(20))
                .andExpect(jsonPath("$.items[*].id").value(contains(
                        first.getId().intValue(), second.getId().intValue(), third.getId().intValue())))
                .andExpect(jsonPath("$.items[*].role").value(contains("CREATOR", "BRAND", "CREATOR")))
                .andExpect(jsonPath("$.items[*].status").value(contains("ACTIVE", "ACTIVE", "SUSPENDED")))
                .andExpect(jsonPath("$.items[0].email").value(first.getEmail()))
                .andExpect(jsonPath("$.items[0].passwordHash").doesNotExist());
    }

    @Test
    void filtersTheListByRoleAndStatusAndPagesThroughIt() throws Exception {
        String marker = "filter-" + UUID.randomUUID();
        AppUser creatorA = createUser(Role.CREATOR, marker + "-a@example.com");
        createUser(Role.BRAND, marker + "-b@example.com");
        AppUser creatorC = createUser(Role.CREATOR, marker + "-c@example.com");
        jdbc.update("UPDATE app_user SET status = 'SUSPENDED' WHERE id = ?", creatorC.getId());

        list(marker, "role", "CREATOR").andExpect(jsonPath("$.totalItems").value(2))
                .andExpect(jsonPath("$.items[*].id").value(contains(
                        creatorA.getId().intValue(), creatorC.getId().intValue())));
        list(marker, "status", "SUSPENDED").andExpect(jsonPath("$.totalItems").value(1))
                .andExpect(jsonPath("$.items[0].id").value(creatorC.getId()));
        list(marker, "role", "BRAND", "status", "SUSPENDED").andExpect(jsonPath("$.totalItems").value(0))
                .andExpect(jsonPath("$.items").isEmpty());
        list(marker, "size", "2", "page", "1").andExpect(jsonPath("$.totalItems").value(3))
                .andExpect(jsonPath("$.page").value(1))
                .andExpect(jsonPath("$.items[*].id").value(contains(creatorC.getId().intValue())));
    }

    @Test
    void typedWildcardsAreMatchedLiterallyAndBadFiltersAreRefused() throws Exception {
        String marker = "wild-" + UUID.randomUUID();
        createUser(Role.CREATOR, marker + "-a@example.com");

        // Unescaped, "_" and "%" would match the "-" and find the account.
        list(marker + "_a").andExpect(jsonPath("$.totalItems").value(0));
        list(marker + "%a").andExpect(jsonPath("$.totalItems").value(0));
        list(marker + "-A").andExpect(jsonPath("$.totalItems").value(1));

        list(marker, "size", "51").andExpect(status().isBadRequest());
        list(marker, "page", "-1").andExpect(status().isBadRequest());
        list(marker, "role", "OWNER").andExpect(status().isBadRequest());
        list("x".repeat(255)).andExpect(status().isBadRequest());
    }

    @Test
    void bothEndpointsRequireAnAdminWithMfa() throws Exception {
        mvc.perform(get(USERS).param("q", creator.getEmail())).andExpect(status().isUnauthorized());
        for (String token : new String[]{bearer(admin, false), bearer(creator, false)}) {
            mvc.perform(get(USERS).param("q", creator.getEmail()).header("Authorization", token))
                    .andExpect(status().isForbidden());
            suspend(token, creator.getId(), REASON).andExpect(status().isForbidden());
        }
        assertThat(statusOf(creator.getId())).isEqualTo(UserStatus.ACTIVE);
        assertThat(suspensionCount(creator.getId())).isZero();
    }

    @Test
    void suspendsAnAccountAndRevokesItsAccessAndRefreshTokens() throws Exception {
        String access = bearer(creator, false);
        String firstRefresh = refreshTokens.start(creator.getId(), false).value();
        String secondRefresh = refreshTokens.start(creator.getId(), false).value();
        mvc.perform(get("/api/me").header("Authorization", access)).andExpect(status().isOk());

        suspend(bearer(admin, true), creator.getId(), REASON)
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("SUSPENDED"));

        assertThat(statusOf(creator.getId())).isEqualTo(UserStatus.SUSPENDED);
        assertThat(jdbc.queryForMap("""
                SELECT actor_user_id, details->>'reason' AS reason
                FROM audit_log WHERE action = 'USER_SUSPENDED' AND entity_type = 'app_user' AND entity_id = ?
                """, creator.getId()))
                .containsEntry("actor_user_id", admin.getId())
                .containsEntry("reason", "Repeated policy violations");
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM outbox WHERE type = ? AND version = 1 AND aggregate_type = 'user'
                    AND aggregate_id = ? AND payload->>'userId' = ? AND payload->>'status' = 'SUSPENDED'
                    AND payload->>'email' = ?
                """, Long.class, UserStatusChangedV1.TYPE, creator.getId().toString(), creator.getId().toString(),
                creator.getEmail()))
                .isOne();
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM outbox WHERE type = ? AND aggregate_id = ? AND payload->>'reason' = 'SUSPENDED'
                """, Long.class, UserSessionsRevokedV1.TYPE, creator.getId().toString())).isOne();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM refresh_token WHERE user_id = ? AND revoked_at IS NOT NULL",
                Long.class, creator.getId())).isEqualTo(2L);
        assertThat(refreshTokens.rotate(firstRefresh)).isEmpty();
        assertThat(refreshTokens.rotate(secondRefresh)).isEmpty();
        assertThatThrownBy(() -> refreshTokens.start(creator.getId(), false))
                .isInstanceOf(SuspendedAccountException.class);
        mvc.perform(get("/api/me").header("Authorization", access)).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/public/auth/login")
                        .cookie(new Cookie("XSRF-TOKEN", "csrf-token")).header("X-XSRF-TOKEN", "csrf-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"" + creator.getEmail() + "\",\"password\":\"" + PASSWORD + "\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail").value("This account is suspended."));
    }

    @Test
    void refusesInvalidReasonsUnknownIdsAndProtectedAccounts() throws Exception {
        String token = bearer(admin, true);
        AppUser otherAdmin = createUser(Role.ADMIN);
        AppUser pending = users.save(AppUser.pending(UUID.randomUUID() + "@example.com", "unused", Role.CREATOR));

        suspend(token, creator.getId(), "{\"reason\":\"  \"}")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors.reason").value("Enter a reason for the suspension."));
        suspend(token, creator.getId(), "{\"reason\":\"" + "x".repeat(1001) + "\"}")
                .andExpect(status().isBadRequest());
        suspend(token, Long.MAX_VALUE, REASON).andExpect(status().isNotFound());
        suspend(token, admin.getId(), REASON).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail").value("You cannot suspend your own account."));
        suspend(token, otherAdmin.getId(), REASON).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail").value("Admin accounts cannot be suspended."));
        suspend(token, pending.getId(), REASON).andExpect(status().isConflict());
        assertThat(statusOf(creator.getId())).isEqualTo(UserStatus.ACTIVE);
        assertThat(statusOf(admin.getId())).isEqualTo(UserStatus.ACTIVE);
        assertThat(statusOf(otherAdmin.getId())).isEqualTo(UserStatus.ACTIVE);
        assertThat(statusOf(pending.getId())).isEqualTo(UserStatus.PENDING_PROFILE);
        assertThat(suspensionCount(creator.getId())).isZero();
    }

    @Test
    void rejectsAnotherSuspensionWithAClearConflict() throws Exception {
        AppUser brand = createUser(Role.BRAND);
        String token = bearer(admin, true);
        suspend(token, brand.getId(), REASON).andExpect(status().isOk());
        suspend(token, brand.getId(), REASON).andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value("This account is already suspended."));
        assertThat(suspensionCount(brand.getId())).isOne();
    }

    @Test
    void concurrentRequestsRecordOnlyOneSuspension() throws Exception {
        String token = bearer(admin, true);
        CountDownLatch start = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            Callable<Integer> request = () -> {
                start.await();
                return suspend(token, creator.getId(), REASON).andReturn().getResponse().getStatus();
            };
            var first = executor.submit(request);
            var second = executor.submit(request);
            start.countDown();

            assertThat(List.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(200, 409);
        }
        assertThat(suspensionCount(creator.getId())).isOne();
    }

    @Test
    void aRolledBackSuspensionKeepsTheAccountAndItsSessionActive() throws Exception {
        String access = bearer(creator, false);
        String refresh = refreshTokens.start(creator.getId(), false).value();
        transaction.executeWithoutResult(tx -> {
            adminUsers.suspend(admin.getId(), creator.getId(), "Policy violations");
            tx.setRollbackOnly();
        });

        assertThat(statusOf(creator.getId())).isEqualTo(UserStatus.ACTIVE);
        assertThat(suspensionCount(creator.getId())).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox WHERE aggregate_type = 'user' AND aggregate_id = ?",
                Long.class, creator.getId().toString())).isZero();
        assertThat(refreshTokens.rotate(refresh)).isPresent();
        mvc.perform(get("/api/me").header("Authorization", access)).andExpect(status().isOk());
    }

    private AppUser createUser(Role role) {
        return createUser(role, UUID.randomUUID() + "@example.com");
    }

    private AppUser createUser(Role role, String email) {
        return users.save(new AppUser(email, passwords.encode(PASSWORD), role));
    }

    /** The admin's user list; {@code filters} are name, value pairs. */
    private ResultActions list(String q, String... filters) throws Exception {
        var request = get(USERS).param("q", q).header("Authorization", bearer(admin, true));
        for (int i = 0; i < filters.length; i += 2) {
            request.param(filters[i], filters[i + 1]);
        }
        return mvc.perform(request);
    }

    private String bearer(AppUser user, boolean mfa) {
        return "Bearer " + accessTokens.issue(user.getId(), user.getEmail(), user.getRole().name(), mfa).value();
    }

    private ResultActions suspend(String bearerToken, long id, String content) throws Exception {
        return mvc.perform(post(USERS + "/{id}/suspend", id).header("Authorization", bearerToken)
                .contentType(MediaType.APPLICATION_JSON).content(content));
    }

    private UserStatus statusOf(long id) {
        return users.findById(id).orElseThrow().getStatus();
    }

    private long suspensionCount(long id) {
        return jdbc.queryForObject("SELECT count(*) FROM audit_log WHERE action = 'USER_SUSPENDED' AND entity_id = ?",
                Long.class, id);
    }
}
