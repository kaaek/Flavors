package com.flavors.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.flavors.TestcontainersConfiguration;
import com.flavors.platform.revocation.RevocationDenyList;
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
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/**
 * The monolith as a JWT resource server, with tokens signed the way the identity service signs them and a real
 * JWKS endpoint: the access cookie and the bearer header both work, signature / expiry / issuer / claims are
 * enforced, the role rules keep their meaning (admin needs the {@code mfa} claim), and a revoked login is refused.
 */
@Import(TestcontainersConfiguration.class)
@SpringBootTest
@AutoConfigureMockMvc
class JwtResourceServerIT {

    static final RSAKey SIGNING_KEY;
    static final RSAKey OTHER_KEY;
    static final HttpServer JWKS_SERVER;

    static {
        try {
            SIGNING_KEY = new RSAKeyGenerator(2048).keyID("test-key").generate();
            OTHER_KEY = new RSAKeyGenerator(2048).keyID("test-key").generate(); // same kid, other key
            byte[] jwks = new JWKSet(SIGNING_KEY.toPublicJWK()).toString().getBytes(StandardCharsets.UTF_8);
            JWKS_SERVER = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            JWKS_SERVER.createContext("/.well-known/jwks.json", exchange -> {
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, jwks.length);
                exchange.getResponseBody().write(jwks);
                exchange.close();
            });
            JWKS_SERVER.start();
        } catch (Exception e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    @DynamicPropertySource
    static void jwks(DynamicPropertyRegistry registry) {
        registry.add("flavors.platform.security.jwks-uri",
                () -> "http://127.0.0.1:" + JWKS_SERVER.getAddress().getPort() + "/.well-known/jwks.json");
    }

    @Autowired
    MockMvc mvc;

    @Autowired
    RevocationDenyList denyList;

    @Test
    void theAccessCookieLogsTheUserInAndTheControllerSeesTheClaims() throws Exception {
        mvc.perform(get("/api/any/whoami").cookie(access(token(7, "BRAND", null))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(7))
                .andExpect(jsonPath("$.role").value("BRAND"))
                .andExpect(jsonPath("$.email").value("user7@example.com"));
    }

    @Test
    void aBearerHeaderWorksToo() throws Exception {
        mvc.perform(get("/api/brand/probe").header("Authorization", "Bearer " + token(7, "BRAND", null)))
                .andExpect(status().isOk());
    }

    @Test
    void roleRulesKeepTheirMeaning() throws Exception {
        mvc.perform(get("/api/brand/probe").cookie(access(token(1, "CREATOR", null))))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/creator/probe").cookie(access(token(1, "BRAND", null))))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/admin/probe").cookie(access(token(1, "BRAND", true))))
                .andExpect(status().isForbidden());
    }

    @Test
    void anAdminNeedsTheMfaClaimEverywhereExceptPublicPaths() throws Exception {
        String passwordOnly = token(9, "ADMIN", null);
        String withMfa = token(9, "ADMIN", true);

        mvc.perform(get("/api/admin/probe").cookie(access(passwordOnly))).andExpect(status().isForbidden());
        mvc.perform(get("/api/any/probe").cookie(access(passwordOnly))).andExpect(status().isForbidden());
        mvc.perform(get("/api/admin/probe").cookie(access(withMfa))).andExpect(status().isOk());
        mvc.perform(get("/api/any/probe").cookie(access(withMfa))).andExpect(status().isOk());
    }

    @Test
    void forgedExpiredForeignAndMalformedTokensAreRefused() throws Exception {
        String forged = sign(OTHER_KEY, 7, "BRAND", null, Instant.now().plusSeconds(300), b -> { });
        String expired = sign(SIGNING_KEY, 7, "BRAND", null, Instant.now().minusSeconds(120), b -> { });
        String foreign = sign(SIGNING_KEY, 7, "BRAND", null, Instant.now().plusSeconds(300),
                b -> b.issuer("http://evil.test"));

        for (String bad : new String[] {forged, expired, foreign, token(7, null, null), token(7, "SUPERUSER", null),
                "not.a.jwt"}) {
            mvc.perform(get("/api/brand/probe").cookie(access(bad))).andExpect(status().isUnauthorized());
        }
    }

    @Test
    void aStaleCookieNeverBreaksPublicPages() throws Exception {
        mvc.perform(get("/api/public/probe").cookie(access("expired.or.revoked"))).andExpect(status().isOk());
    }

    @Test
    void aRevokedLoginIsRefusedImmediatelyAndALaterOneIsNot() throws Exception {
        String before = token(4242, "BRAND", null);
        mvc.perform(get("/api/brand/probe").cookie(access(before))).andExpect(status().isOk());

        // What identity's "user sessions revoked" event does in every service.
        denyList.revokeSessions(4242, Instant.now());

        mvc.perform(get("/api/brand/probe").cookie(access(before))).andExpect(status().isUnauthorized());
        String after = sign(SIGNING_KEY, 4242, "BRAND", null, Instant.now().plusSeconds(300),
                b -> b.issueTime(Date.from(Instant.now().plusSeconds(5))));
        mvc.perform(get("/api/brand/probe").cookie(access(after))).andExpect(status().isOk());
        assertThat(denyList.isRevoked(7, Instant.now())).isFalse();
    }

    private static Cookie access(String value) {
        return new Cookie("flavors_access", value);
    }

    private static String token(long id, String role, Boolean mfa) {
        return sign(SIGNING_KEY, id, role, mfa, Instant.now().plusSeconds(300), b -> { });
    }

    private static String sign(RSAKey key, long id, String role, Boolean mfa, Instant expiresAt,
                               Consumer<JWTClaimsSet.Builder> customize) {
        try {
            JWTClaimsSet.Builder claims = new JWTClaimsSet.Builder()
                    .subject(String.valueOf(id))
                    .issuer("http://identity.test")
                    .issueTime(Date.from(Instant.now().minusSeconds(1)))
                    .expirationTime(Date.from(expiresAt))
                    .claim("email", "user" + id + "@example.com");
            if (role != null) {
                claims.claim("role", role);
            }
            if (mfa != null) {
                claims.claim("mfa", mfa);
            }
            customize.accept(claims);
            SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.getKeyID()).build(),
                    claims.build());
            jwt.sign(new RSASSASigner(key));
            return jwt.serialize();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
