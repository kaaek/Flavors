package com.flavors.identity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.flavors.TestcontainersConfiguration;
import com.flavors.entity.AppUser;
import com.flavors.enums.Role;
import com.flavors.repository.AppUserRepository;
import com.flavors.service.PasswordResetMailSender;
import com.flavors.service.impl.AdminTotp;
import com.jayway.jsonpath.JsonPath;
import com.nimbusds.jose.crypto.RSASSAVerifier;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jwt.SignedJWT;
import jakarta.servlet.http.Cookie;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.web.util.WebUtils;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

/**
 * The whole identity service over HTTP with a real database and real tokens: login sets HttpOnly cookies, the
 * access token is accepted by the resource server, refresh rotates, logout and password reset end logins, the
 * admin second factor sets the {@code mfa} claim, and the internal API creates and activates registrations.
 */
@Import(TestcontainersConfiguration.class)
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "flavors.admin-mfa.encryption-key=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=",
        "flavors.identity.cookies.secure=true"})
class AuthFlowIT {

    private static final String CSRF = "csrf-token";

    @Autowired MockMvc mvc;
    @Autowired AppUserRepository users;
    @Autowired PasswordEncoder passwordEncoder;
    @Autowired JdbcTemplate jdbc;
    @Autowired AdminTotp totp;
    @Autowired RSAKey signingKey;
    @MockitoBean PasswordResetMailSender mailSender;

    // ---- login and the access token ----------------------------------------------------------------

    @Test
    void loginSetsHttpOnlySecureLaxCookiesAndAnAccessTokenWithTheRightClaims() throws Exception {
        String email = brand("right-password").email();

        MvcResult login = login(email, "right-password").andExpect(status().isOk())
                .andExpect(jsonPath("$.email").value(email)).andExpect(jsonPath("$.role").value("BRAND"))
                .andReturn();

        List<String> cookies = login.getResponse().getHeaders(HttpHeaders.SET_COOKIE);
        String access = cookies.stream().filter(c -> c.startsWith("flavors_access=")).findFirst().orElseThrow();
        String refresh = cookies.stream().filter(c -> c.startsWith("flavors_refresh=")).findFirst().orElseThrow();
        assertThat(access).contains("HttpOnly", "Secure", "SameSite=Lax", "Path=/", "Max-Age=300");
        assertThat(refresh).contains("HttpOnly", "Secure", "SameSite=Lax", "Path=/api/auth");

        SignedJWT jwt = SignedJWT.parse(cookie(login, "flavors_access"));
        assertThat(jwt.getHeader().getAlgorithm().getName()).isEqualTo("RS256");
        assertThat(jwt.getJWTClaimsSet().getSubject()).isEqualTo(String.valueOf(idOf(email)));
        assertThat(jwt.getJWTClaimsSet().getStringClaim("role")).isEqualTo("BRAND");
        assertThat(jwt.getJWTClaimsSet().getBooleanClaim("mfa")).isFalse();
        assertThat(jwt.getJWTClaimsSet().getIssuer()).isEqualTo("http://identity.test");
        assertThat(jwt.getJWTClaimsSet().getExpirationTime().toInstant()
                .getEpochSecond() - jwt.getJWTClaimsSet().getIssueTime().toInstant().getEpochSecond())
                .isEqualTo(300);
    }

    @Test
    void theAccessCookieAuthenticatesApiCallsAndTheJwksVerifiesIt() throws Exception {
        String email = brand("right-password").email();
        MvcResult login = login(email, "right-password").andReturn();

        mvc.perform(get("/api/me").cookie(new Cookie("flavors_access", cookie(login, "flavors_access"))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.email").value(email));

        String jwks = mvc.perform(get("/.well-known/jwks.json")).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        RSAKey published = (RSAKey) JWKSet.parse(jwks).getKeys().getFirst();
        assertThat(published.isPrivate()).isFalse();
        assertThat(published.getKeyID()).isEqualTo(signingKey.getKeyID());
        assertThat(SignedJWT.parse(cookie(login, "flavors_access")).verify(new RSASSAVerifier(published))).isTrue();
    }

    @Test
    void aStaleAccessCookieDoesNotBlockLoginOrRefresh() throws Exception {
        String email = brand("right-password").email();
        Cookie stale = new Cookie("flavors_access", "expired.or.revoked");

        mvc.perform(get("/api/me").cookie(stale)).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/public/auth/login").cookie(stale).cookie(csrfCookie())
                        .header("X-XSRF-TOKEN", CSRF).contentType(MediaType.APPLICATION_JSON)
                        .content(credentials(email, "right-password")))
                .andExpect(status().isOk());
    }

    @Test
    void wrongPasswordSetsNoCookies() throws Exception {
        String email = brand("right-password").email();

        MvcResult result = login(email, "wrong").andExpect(status().isUnauthorized()).andReturn();

        assertThat(result.getResponse().getHeaders(HttpHeaders.SET_COOKIE)).isEmpty();
    }

    @Test
    void loginNeedsTheCsrfToken() throws Exception {
        mvc.perform(post("/api/public/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content(credentials("a@example.com", "x")))
                .andExpect(status().isForbidden());
    }

    // ---- refresh -----------------------------------------------------------------------------------

    @Test
    void refreshRotatesTheTokenAndASpentTokenRevokesTheWholeFamily() throws Exception {
        String email = brand("right-password").email();
        MvcResult login = login(email, "right-password").andReturn();
        String first = cookie(login, "flavors_refresh");

        MvcResult refreshed = refresh(first).andExpect(status().isOk())
                .andExpect(jsonPath("$.email").value(email)).andReturn();
        String second = cookie(refreshed, "flavors_refresh");
        assertThat(second).isNotEqualTo(first);
        assertThat(cookie(refreshed, "flavors_access")).isNotBlank();

        // The first token is spent. Presenting it again looks like theft: the family dies, including `second`.
        refresh(first).andExpect(status().isUnauthorized());
        refresh(second).andExpect(status().isUnauthorized());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_log WHERE action = 'REFRESH_TOKEN_REUSE' "
                + "AND entity_id = ?", Integer.class, idOf(email))).isOne();
    }

    @Test
    void refreshWithoutAValidTokenIs401AndClearsTheCookies() throws Exception {
        MvcResult result = mvc.perform(post("/api/auth/refresh").cookie(csrfCookie()).header("X-XSRF-TOKEN", CSRF))
                .andExpect(status().isUnauthorized()).andReturn();

        assertThat(result.getResponse().getHeaders(HttpHeaders.SET_COOKIE))
                .anyMatch(c -> c.startsWith("flavors_access=") && c.contains("Max-Age=0"));
        refresh("not-a-token").andExpect(status().isUnauthorized());
    }

    @Test
    void aSuspendedUserCannotRefresh() throws Exception {
        String email = brand("right-password").email();
        String refresh = cookie(login(email, "right-password").andReturn(), "flavors_refresh");
        jdbc.update("UPDATE app_user SET status = 'SUSPENDED' WHERE lower(email) = lower(?)", email);

        refresh(refresh).andExpect(status().isUnauthorized());
    }

    // ---- logout and password reset ----------------------------------------------------------------

    @Test
    void logoutRevokesTheRefreshTokenAndClearsTheCookies() throws Exception {
        String email = brand("right-password").email();
        MvcResult login = login(email, "right-password").andReturn();
        String refresh = cookie(login, "flavors_refresh");

        MvcResult logout = mvc.perform(post("/api/auth/logout")
                        .cookie(new Cookie("flavors_access", cookie(login, "flavors_access")))
                        .cookie(new Cookie("flavors_refresh", refresh)).cookie(csrfCookie())
                        .header("X-XSRF-TOKEN", CSRF))
                .andExpect(status().isOk()).andExpect(jsonPath("$.message").value("Logged out.")).andReturn();

        assertThat(logout.getResponse().getHeaders(HttpHeaders.SET_COOKIE))
                .anyMatch(c -> c.startsWith("flavors_refresh=") && c.contains("Max-Age=0"))
                .anyMatch(c -> c.startsWith("flavors_access=") && c.contains("Max-Age=0"));
        refresh(refresh).andExpect(status().isUnauthorized());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_log WHERE action = 'LOGOUT' AND entity_id = ?",
                Integer.class, idOf(email))).isOne();
    }

    @Test
    void logoutWorksWithoutAnAccessTokenAndStillRevokesTheFamily() throws Exception {
        String email = brand("right-password").email();
        String refresh = cookie(login(email, "right-password").andReturn(), "flavors_refresh");

        MvcResult logout = mvc.perform(post("/api/auth/logout")
                        .cookie(new Cookie("flavors_access", "expired.or.garbage"))
                        .cookie(new Cookie("flavors_refresh", refresh)).cookie(csrfCookie())
                        .header("X-XSRF-TOKEN", CSRF))
                .andExpect(status().isOk()).andReturn();

        assertThat(logout.getResponse().getHeaders(HttpHeaders.SET_COOKIE))
                .anyMatch(c -> c.startsWith("flavors_refresh=") && c.contains("Max-Age=0"))
                .anyMatch(c -> c.startsWith("flavors_access=") && c.contains("Max-Age=0"));
        refresh(refresh).andExpect(status().isUnauthorized());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_log WHERE action = 'LOGOUT' AND entity_id = ?",
                Integer.class, idOf(email))).isOne();
    }

    @Test
    void logoutStillRequiresTheCsrfToken() throws Exception {
        mvc.perform(post("/api/auth/logout")).andExpect(status().isForbidden());
    }

    @Test
    void passwordResetEndsEveryLoginAtOnce() throws Exception {
        String email = brand("old-password").email();
        MvcResult login = login(email, "old-password").andReturn();
        Cookie access = new Cookie("flavors_access", cookie(login, "flavors_access"));
        mvc.perform(get("/api/me").cookie(access)).andExpect(status().isOk());

        ArgumentCaptor<String> token = ArgumentCaptor.forClass(String.class);
        mvc.perform(post("/api/public/auth/password-reset/request").cookie(csrfCookie())
                        .header("X-XSRF-TOKEN", CSRF).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"" + email + "\"}"))
                .andExpect(status().isOk());
        verify(mailSender, timeout(5000)).sendResetLink(eq(email), token.capture());
        mvc.perform(post("/api/public/auth/password-reset/confirm").cookie(csrfCookie())
                        .header("X-XSRF-TOKEN", CSRF).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"token\":\"" + token.getValue() + "\",\"password\":\"new-password\"}"))
                .andExpect(status().isOk());

        // The access token has 4+ minutes left, yet it is refused right away (deny-list), and so is refresh.
        mvc.perform(get("/api/me").cookie(access)).andExpect(status().isUnauthorized());
        refresh(cookie(login, "flavors_refresh")).andExpect(status().isUnauthorized());
        // The user logs in again with the new password (iat has one-second resolution, so wait it out).
        Thread.sleep(1100);
        MvcResult again = login(email, "new-password").andExpect(status().isOk()).andReturn();
        mvc.perform(get("/api/me").cookie(new Cookie("flavors_access", cookie(again, "flavors_access"))))
                .andExpect(status().isOk());
    }

    // ---- admin second factor -----------------------------------------------------------------------

    @Test
    void adminLoginNeedsTheSecondFactorAndOnlyThenGetsTheMfaClaim() throws Exception {
        String email = UUID.randomUUID() + "@example.com";
        users.save(new AppUser(email, passwordEncoder.encode("admin-password"), Role.ADMIN));

        // Step 1: password only. No access token, only a challenge cookie.
        MvcResult step1 = login(email, "admin-password").andExpect(status().isOk())
                .andExpect(jsonPath("$.mfaRequired").value(true)).andExpect(jsonPath("$.enrolled").value(false))
                .andReturn();
        assertThat(step1.getResponse().getHeaders(HttpHeaders.SET_COOKIE))
                .noneMatch(c -> c.startsWith("flavors_access="))
                .anyMatch(c -> c.startsWith("flavors_mfa_challenge=") && c.contains("Path=/api/public/auth/mfa"));
        Cookie challenge = new Cookie("flavors_mfa_challenge", cookie(step1, "flavors_mfa_challenge"));
        // The challenge is not an access token, even if sent as one.
        mvc.perform(get("/api/me").cookie(new Cookie("flavors_access", challenge.getValue())))
                .andExpect(status().isUnauthorized());

        // Step 2: enrollment (first time) with an authenticator code.
        MvcResult start = mvc.perform(post("/api/public/auth/mfa/enroll/start").cookie(challenge)
                        .cookie(csrfCookie()).header("X-XSRF-TOKEN", CSRF))
                .andExpect(status().isOk()).andReturn();
        String manualKey = JsonPath.read(start.getResponse().getContentAsString(), "$.manualKey");
        Cookie enrolling = new Cookie("flavors_mfa_challenge", cookie(start, "flavors_mfa_challenge"));
        String secret = base64FromBase32(manualKey);
        String code = totp.codeAt(secret, totp.currentStep());

        MvcResult confirm = mvc.perform(post("/api/public/auth/mfa/enroll/confirm").cookie(enrolling)
                        .cookie(csrfCookie()).header("X-XSRF-TOKEN", CSRF).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"" + code + "\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.user.role").value("ADMIN"))
                .andExpect(jsonPath("$.recoveryCodes.length()").value(10)).andReturn();

        SignedJWT jwt = SignedJWT.parse(cookie(confirm, "flavors_access"));
        assertThat(jwt.getJWTClaimsSet().getBooleanClaim("mfa")).isTrue();
        assertThat(jwt.getJWTClaimsSet().getStringClaim("role")).isEqualTo("ADMIN");
        Cookie access = new Cookie("flavors_access", cookie(confirm, "flavors_access"));
        mvc.perform(get("/api/me").cookie(access)).andExpect(status().isOk());

        // The refreshed session keeps the second factor.
        MvcResult refreshed = refresh(cookie(confirm, "flavors_refresh")).andExpect(status().isOk()).andReturn();
        assertThat(SignedJWT.parse(cookie(refreshed, "flavors_access")).getJWTClaimsSet().getBooleanClaim("mfa"))
                .isTrue();

        // A later login: password, then the verify step with the next code.
        MvcResult login2 = login(email, "admin-password").andExpect(jsonPath("$.enrolled").value(true))
                .andReturn();
        mvc.perform(post("/api/public/auth/mfa/verify")
                        .cookie(new Cookie("flavors_mfa_challenge", cookie(login2, "flavors_mfa_challenge")))
                        .cookie(csrfCookie()).header("X-XSRF-TOKEN", CSRF).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"123456\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("Invalid authentication code"));
        mvc.perform(post("/api/public/auth/mfa/verify")
                        .cookie(new Cookie("flavors_mfa_challenge", cookie(login2, "flavors_mfa_challenge")))
                        .cookie(csrfCookie()).header("X-XSRF-TOKEN", CSRF).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"" + totp.codeAt(secret, totp.currentStep() + 1) + "\"}"))
                .andExpect(status().isOk());
    }

    @Test
    void mfaStepsWithoutAChallengeAreRefused() throws Exception {
        mvc.perform(post("/api/public/auth/mfa/verify").cookie(csrfCookie()).header("X-XSRF-TOKEN", CSRF)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"code\":\"123456\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("MFA challenge expired. Please log in again."));
    }

    // ---- internal user API (registration) ----------------------------------------------------------

    @Test
    void internalApiCreatesAPendingUserThatCannotLogInUntilActivated() throws Exception {
        String email = UUID.randomUUID() + "@example.com";

        MvcResult created = internal(post("/internal/users"), "{\"email\":\"" + email
                + "\",\"password\":\"right-password\",\"role\":\"BRAND\"}")
                .andExpect(status().isCreated()).andExpect(jsonPath("$.status").value("PENDING_PROFILE"))
                .andReturn();
        long id = ((Number) JsonPath.read(created.getResponse().getContentAsString(), "$.id")).longValue();

        login(email, "right-password").andExpect(status().isUnauthorized());
        internal(post("/internal/users"), "{\"email\":\"" + email.toUpperCase()
                + "\",\"password\":\"x-password\",\"role\":\"BRAND\"}").andExpect(status().isConflict());

        internal(post("/internal/users/" + id + "/activate"), null).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACTIVE"));
        internal(post("/internal/users/" + id + "/activate"), null).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACTIVE"));
        login(email, "right-password").andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox WHERE type = 'identity.user-status-changed' "
                + "AND aggregate_id = ?", Integer.class, String.valueOf(id))).isOne();

        // A real account is never deleted through the pending call.
        internal(delete("/internal/users/" + id + "/pending"), null).andExpect(status().isConflict());
    }

    @Test
    void internalApiDeletesAPendingUserAndRefusesAdminsAndBadKeys() throws Exception {
        String email = UUID.randomUUID() + "@example.com";
        MvcResult created = internal(post("/internal/users"), "{\"email\":\"" + email
                + "\",\"password\":\"right-password\",\"role\":\"CREATOR\"}").andExpect(status().isCreated())
                .andReturn();
        long id = ((Number) JsonPath.read(created.getResponse().getContentAsString(), "$.id")).longValue();

        internal(delete("/internal/users/" + id + "/pending"), null).andExpect(status().isNoContent());
        assertThat(users.findByEmailIgnoreCase(email)).isEmpty();
        internal(delete("/internal/users/" + id + "/pending"), null).andExpect(status().isNoContent());

        internal(post("/internal/users"), "{\"email\":\"" + UUID.randomUUID()
                + "@example.com\",\"password\":\"right-password\",\"role\":\"ADMIN\"}")
                .andExpect(status().isBadRequest());
        mvc.perform(post("/internal/users").contentType(MediaType.APPLICATION_JSON)
                        .header("X-Flavors-Internal-Key", "wrong").content("{}"))
                .andExpect(status().isUnauthorized());
        mvc.perform(post("/internal/users").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void aRetriedInternalCreateWithTheSameIdempotencyKeyMakesOneUser() throws Exception {
        String email = UUID.randomUUID() + "@example.com";
        String key = UUID.randomUUID().toString();
        String body = "{\"email\":\"" + email + "\",\"password\":\"right-password\",\"role\":\"BRAND\"}";

        MvcResult first = mvc.perform(post("/internal/users").contentType(MediaType.APPLICATION_JSON)
                .header("X-Flavors-Internal-Key", "test-internal-key").header("Idempotency-Key", key)
                .content(body)).andExpect(status().isCreated()).andReturn();
        MvcResult retry = mvc.perform(post("/internal/users").contentType(MediaType.APPLICATION_JSON)
                .header("X-Flavors-Internal-Key", "test-internal-key").header("Idempotency-Key", key)
                .content(body)).andExpect(status().isCreated()).andReturn();

        assertThat((Object) JsonPath.read(retry.getResponse().getContentAsString(), "$.id"))
                .isEqualTo(JsonPath.read(first.getResponse().getContentAsString(), "$.id"));
    }

    // ---- helpers ------------------------------------------------------------------------------------

    private record Registered(String email) { }

    private Registered brand(String password) {
        String email = UUID.randomUUID() + "@example.com";
        users.save(new AppUser(email, passwordEncoder.encode(password), Role.BRAND));
        return new Registered(email);
    }

    private long idOf(String email) {
        return users.findByEmailIgnoreCase(email).orElseThrow().getId();
    }

    private static Cookie csrfCookie() {
        return new Cookie("XSRF-TOKEN", CSRF);
    }

    private static String credentials(String email, String password) {
        return "{\"email\":\"" + email + "\",\"password\":\"" + password + "\"}";
    }

    private org.springframework.test.web.servlet.ResultActions login(String email, String password) throws Exception {
        return mvc.perform(post("/api/public/auth/login").cookie(csrfCookie()).header("X-XSRF-TOKEN", CSRF)
                .contentType(MediaType.APPLICATION_JSON).content(credentials(email, password)));
    }

    private org.springframework.test.web.servlet.ResultActions refresh(String refreshToken) throws Exception {
        return mvc.perform(post("/api/auth/refresh").cookie(new Cookie("flavors_refresh", refreshToken))
                .cookie(csrfCookie()).header("X-XSRF-TOKEN", CSRF));
    }

    private org.springframework.test.web.servlet.ResultActions internal(MockHttpServletRequestBuilder request,
                                                                        String body) throws Exception {
        request.header("X-Flavors-Internal-Key", "test-internal-key");
        if (body != null) {
            request.contentType(MediaType.APPLICATION_JSON).content(body);
        }
        return mvc.perform(request);
    }

    /** The value of a cookie the response set (the last one wins, like in a browser). */
    private static String cookie(MvcResult result, String name) {
        String value = null;
        for (String header : result.getResponse().getHeaders(HttpHeaders.SET_COOKIE)) {
            if (header.startsWith(name + "=")) {
                value = header.substring(name.length() + 1, header.indexOf(';'));
            }
        }
        assertThat(value).as("cookie " + name).isNotNull();
        return value;
    }

    private static String base64FromBase32(String base32) {
        String alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        int buffer = 0;
        int bits = 0;
        for (char c : base32.toCharArray()) {
            buffer = (buffer << 5) | alphabet.indexOf(c);
            bits += 5;
            if (bits >= 8) {
                bits -= 8;
                out.write((buffer >>> bits) & 0xFF);
            }
        }
        return java.util.Base64.getEncoder().withoutPadding().encodeToString(out.toByteArray());
    }
}
