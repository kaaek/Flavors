package com.flavors.config;

import com.flavors.dto.CurrentUser;
import com.flavors.enums.Role;
import com.flavors.platform.revocation.RevocationDenyList;
import com.flavors.platform.security.PlatformJwt;
import com.flavors.platform.security.PlatformSecurityConfiguration;
import com.flavors.platform.security.PlatformSecurityProperties;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.web.SecurityFilterChain;
import tools.jackson.databind.json.JsonMapper;

/**
 * Who may call what. See docs/Architecture.md §5.
 *
 * <p>Since EEC-95 P1a the monolith no longer logs anyone in: the identity service does, and sends the browser
 * a short-lived access token (JWT) in an HttpOnly cookie. This class is a JWT resource server built from the
 * shared platform library: the role rules, the CSRF double-submit cookie and the 401/403 JSON errors are
 * the platform's (the same rules the monolith had before), and the logged-in user is rebuilt from the
 * token's claims on every request.
 */
@Configuration(proxyBeanMethods = false)
// Lets features add finer checks on methods, e.g. "this campaign belongs to the current brand"
// (NF-1) with @PreAuthorize.
@EnableMethodSecurity
@EnableConfigurationProperties(PlatformSecurityProperties.class)
public class SecurityConfig {

    /** Validates tokens against identity's public keys (FLAVORS_JWKS_URI), and refuses revoked logins. */
    @Bean
    JwtDecoder jwtDecoder(PlatformSecurityProperties properties, ObjectProvider<RevocationDenyList> denyList) {
        return PlatformJwt.decoder(properties, denyList.getIfAvailable());
    }

    @Bean
    SecurityFilterChain securityFilterChain(HttpSecurity http, JsonMapper jsonMapper,
                                            PlatformSecurityProperties properties, JwtDecoder jwtDecoder)
            throws Exception {
        PlatformSecurityConfiguration.configure(http, properties,
                new com.flavors.platform.security.ProblemDetailSecurityHandler(jsonMapper), jwtDecoder,
                new PlatformSecurityConfiguration.Options(
                        jwt -> authentication(jwt),
                        // The internal API (/internal/**) is never routed by the gateway and has its own lock, the
                        // shared internal key (InternalApiKeyFilter): no user is signed in on those calls.
                        auth -> auth.requestMatchers("/internal/**").permitAll(),
                        // This jar also serves the SPA's files and client-side routes (SpaForwardingConfig)
                        // and the API documentation; the SPA itself checks the role (RequireRole).
                        true));
        // Service-to-service calls carry no browser cookie, so there is nothing to forge.
        http.csrf(csrf -> csrf.ignoringRequestMatchers("/internal/**"));
        return http.build();
    }

    /** The logged-in user from the token's claims: {@code sub}, {@code role}, {@code email}, {@code mfa}. */
    static UsernamePasswordAuthenticationToken authentication(Jwt jwt) {
        com.flavors.platform.security.CurrentUser claims = com.flavors.platform.security.CurrentUser.fromJwt(jwt);
        CurrentUser user = new CurrentUser(claims.id(), claims.email(), Role.valueOf(claims.role().name()), null,
                true);
        // ROLE_<role>, plus ROLE_ADMIN_MFA only when the admin's token has the mfa claim.
        return UsernamePasswordAuthenticationToken.authenticated(user, jwt, claims.authorities());
    }
}
