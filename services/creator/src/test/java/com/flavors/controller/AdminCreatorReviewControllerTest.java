package com.flavors.controller;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.flavors.dto.CreatorReviewResponse;
import com.flavors.dto.PendingCreatorResponse;
import com.flavors.enums.VerificationStatus;
import com.flavors.exception.ReviewNotAllowedException;
import com.flavors.platform.revocation.RevocationDenyList;
import com.flavors.service.CreatorReviewService;
import com.flavors.support.RegistrationWebSliceConfig;
import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpServer;
import jakarta.servlet.http.Cookie;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.http.MediaType;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

@WebMvcTest(AdminCreatorReviewController.class)
@ContextConfiguration(classes = {AdminCreatorReviewController.class, RegistrationWebSliceConfig.class,
        AdminCreatorReviewControllerTest.RevocationConfig.class})
class AdminCreatorReviewControllerTest {

    private static HttpServer jwks;
    private static RSAKey signingKey;

    @DynamicPropertySource
    static void identityJwks(DynamicPropertyRegistry properties) throws IOException, JOSEException {
        signingKey = new RSAKeyGenerator(2048).keyID("creator-review-test").generate();
        byte[] publicKeys = new JWKSet(signingKey.toPublicJWK()).toString().getBytes(StandardCharsets.UTF_8);
        jwks = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        jwks.createContext("/.well-known/jwks.json", exchange -> {
            try (exchange) {
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, publicKeys.length);
                exchange.getResponseBody().write(publicKeys);
            }
        });
        jwks.start();
        properties.add("flavors.platform.security.jwks-uri",
                () -> "http://127.0.0.1:" + jwks.getAddress().getPort() + "/.well-known/jwks.json");
    }

    @AfterAll
    static void stopJwks() {
        if (jwks != null) {
            jwks.stop(0);
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class RevocationConfig {
        @Bean
        RevocationDenyList denyList() {
            return new RevocationDenyList(Duration.ofMinutes(10), Clock.systemUTC());
        }
    }


    @Autowired
    MockMvc mvc;

    @Autowired
    RevocationDenyList denyList;

    @MockitoBean
    CreatorReviewService reviews;

    @Test
    void adminSeesTheQueue() throws Exception {
        when(reviews.listPending()).thenReturn(List.of(
                new PendingCreatorResponse(7, "Lara", "Street food", "Beirut", Instant.parse("2026-10-31T10:00:00Z"))));

        mvc.perform(get("/api/admin/creators/pending").with(verifiedAdmin()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].id").value(7))
                .andExpect(jsonPath("$[0].displayName").value("Lara"));
    }

    @Test // TC-F20.1.1
    void adminApprovesAndTheDecisionIsAttributedToThem() throws Exception {
        when(reviews.approve(1L, 7L)).thenReturn(review(VerificationStatus.APPROVED, null));

        mvc.perform(withCsrf(post("/api/admin/creators/7/approve")).with(verifiedAdmin()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.verificationStatus").value("APPROVED"));

        verify(reviews).approve(1L, 7L);
    }

    @Test // TC-F20.1.2
    void rejectingWithoutAReasonIsRefused() throws Exception {
        mvc.perform(withCsrf(post("/api/admin/creators/7/reject"))
                        .with(verifiedAdmin())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\": \"  \"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors.reason").value("A reason is required to reject a profile."));

        verifyNoInteractions(reviews);
    }

    @Test // TC-F20.1.2
    void rejectingWithAReasonWorks() throws Exception {
        when(reviews.reject(eq(1L), eq(7L), any()))
                .thenReturn(review(VerificationStatus.REJECTED, "Account is private."));

        mvc.perform(withCsrf(post("/api/admin/creators/7/reject"))
                        .with(verifiedAdmin())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\": \"Account is private.\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.verificationStatus").value("REJECTED"))
                .andExpect(jsonPath("$.rejectionReason").value("Account is private."));
    }

    @Test // TC-F20.1.3
    void approvalIsBlockedWhenTheSocialAccountNeedsReconnection() throws Exception {
        doThrow(new ReviewNotAllowedException("Needs reconnection: approval is blocked."))
                .when(reviews).approve(1L, 7L);

        mvc.perform(withCsrf(post("/api/admin/creators/7/approve")).with(verifiedAdmin()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value("Needs reconnection: approval is blocked."));
    }

    @Test
    void aCreatorCannotUseTheAdminArea() throws Exception {
        mvc.perform(post("/api/admin/creators/7/approve")
                        .header("Authorization", "Bearer " + token(7, "CREATOR", true)))
                .andExpect(status().isForbidden());

        verifyNoInteractions(reviews);
    }

    @Test
    void notLoggedInGets401() throws Exception {
        mvc.perform(get("/api/admin/creators/pending")).andExpect(status().isUnauthorized());
        verifyNoInteractions(reviews);
    }

    @Test
    void adminWithoutCompletedMfaIsForbidden() throws Exception {
        mvc.perform(get("/api/admin/creators/pending")
                        .header("Authorization", "Bearer " + token(1, "ADMIN", false)))
                .andExpect(status().isForbidden());
        verifyNoInteractions(reviews);
    }

    @Test
    void revokedMfaAdminTokenIsUnauthorized() throws Exception {
        String revoked = token(91, "ADMIN", true);
        denyList.revokeSessions(91, Instant.now());
        mvc.perform(get("/api/admin/creators/pending").header("Authorization", "Bearer " + revoked))
                .andExpect(status().isUnauthorized());
        verifyNoInteractions(reviews);
    }

    @Test
    void adminCookieMutationRequiresCsrf() throws Exception {
        mvc.perform(post("/api/admin/creators/7/approve").with(verifiedAdmin()))
                .andExpect(status().isForbidden());
        verifyNoInteractions(reviews);
    }

    @Test
    void adminCanReadTheCreatorDetails() throws Exception {
        when(reviews.get(7)).thenReturn(review(VerificationStatus.PENDING_APPROVAL, null));
        mvc.perform(get("/api/admin/creators/7").with(verifiedAdmin()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.email").value("lara@example.com"))
                .andExpect(jsonPath("$.socialAccounts").isArray());
    }

    private static MockHttpServletRequestBuilder withCsrf(MockHttpServletRequestBuilder request) {
        return request.cookie(new Cookie("XSRF-TOKEN", "token")).header("X-XSRF-TOKEN", "token");
    }

    private static CreatorReviewResponse review(VerificationStatus status, String reason) {
        return new CreatorReviewResponse(7, "lara@example.com", "Lara", null, "Street food", "Beirut", 10000, 30000,
                status, reason, false, Instant.parse("2026-10-31T10:00:00Z"), null, List.of());
    }

    private static RequestPostProcessor verifiedAdmin() throws JOSEException {
        Cookie access = new Cookie("flavors_access", token(1, "ADMIN", true));
        return request -> {
            List<Cookie> cookies = new ArrayList<>();
            if (request.getCookies() != null) {
                cookies.addAll(List.of(request.getCookies()));
            }
            cookies.add(access);
            request.setCookies(cookies.toArray(Cookie[]::new));
            return request;
        };
    }

    private static String token(long userId, String role, boolean mfa) throws JOSEException {
        Instant now = Instant.now();
        SignedJWT token = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(signingKey.getKeyID()).build(),
                new JWTClaimsSet.Builder().subject(Long.toString(userId)).claim("role", role).claim("mfa", mfa)
                        .issueTime(Date.from(now)).expirationTime(Date.from(now.plusSeconds(300))).build());
        token.sign(new RSASSASigner(signingKey));
        return token.serialize();
    }
}
