package com.flavors.config;

import com.flavors.platform.security.PlatformJwt;
import com.flavors.platform.security.PlatformSecurityConfiguration;
import com.flavors.platform.security.PlatformSecurityProperties;
import com.flavors.platform.security.ProblemDetailSecurityHandler;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.web.SecurityFilterChain;

/**
 * The platform's JWT resource-server rules (the same path rules the monolith had: {@code /api/creator/**} needs
 * CREATOR, {@code /api/brand/**} BRAND, {@code /api/admin/**} the admin-with-MFA authority), plus the internal API
 * ({@code /internal/**}): never routed by the gateway and guarded by its own lock, the shared internal key
 * ({@link InternalApiKeyFilter}). No user is signed in on those calls.
 */
@Configuration(proxyBeanMethods = false)
public class ProofSecurityConfig {

    @Bean
    SecurityFilterChain proofSecurityFilterChain(HttpSecurity http, PlatformSecurityProperties properties,
                                                 ProblemDetailSecurityHandler errors, JwtDecoder jwtDecoder)
            throws Exception {
        PlatformSecurityConfiguration.configure(http, properties, errors, jwtDecoder,
                new PlatformSecurityConfiguration.Options(PlatformJwt.converter(),
                        auth -> auth.requestMatchers("/internal/**").permitAll(), false));
        // Service-to-service calls carry no browser cookie, so there is nothing to forge.
        http.csrf(csrf -> csrf.ignoringRequestMatchers("/internal/**"));
        return http.build();
    }
}
