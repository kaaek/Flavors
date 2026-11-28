package com.flavors.identity;

import com.flavors.platform.security.PlatformJwt;
import com.flavors.platform.security.PlatformSecurityConfiguration;
import com.flavors.platform.security.PlatformSecurityProperties;
import com.flavors.platform.security.ProblemDetailSecurityHandler;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.config.annotation.authentication.configuration.AuthenticationConfiguration;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.web.SecurityFilterChain;

/**
 * Identity is a resource server like every other service (platform rules, unchanged in meaning), plus the few
 * paths that cannot require a login: the JWKS, the refresh call (its access token has expired by definition),
 * logout (an idle page must still be able to end its session)
 * and the internal API (guarded by its own key, never routed by the gateway).
 */
@Configuration(proxyBeanMethods = false)
public class IdentitySecurityConfig {

    @Bean
    SecurityFilterChain identitySecurityFilterChain(HttpSecurity http, PlatformSecurityProperties properties,
                                                    ProblemDetailSecurityHandler errors, JwtDecoder jwtDecoder)
            throws Exception {
        PlatformSecurityConfiguration.configure(http, properties, errors, jwtDecoder,
                new PlatformSecurityConfiguration.Options(PlatformJwt.converter(),
                        auth -> auth.requestMatchers("/.well-known/**", "/internal/**", "/api/auth/refresh",
                                "/api/auth/logout").permitAll(),
                        false));
        // Service-to-service calls carry no browser cookie, so there is nothing to forge.
        http.csrf(csrf -> csrf.ignoringRequestMatchers("/internal/**"));
        return http.build();
    }

    @Bean
    AuthenticationManager authenticationManager(AuthenticationConfiguration configuration) throws Exception {
        return configuration.getAuthenticationManager();
    }

    /**
     * Hashes passwords with BCrypt. The delegating encoder stores the algorithm with the hash
     * ({@code {bcrypt}$2a$...}), so it can be changed later without breaking existing passwords.
     */
    @Bean
    PasswordEncoder passwordEncoder() {
        return PasswordEncoderFactories.createDelegatingPasswordEncoder();
    }
}
