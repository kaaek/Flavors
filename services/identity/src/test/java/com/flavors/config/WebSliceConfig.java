package com.flavors.config;

import com.flavors.identity.IdentityProperties;
import com.flavors.platform.security.PlatformSecurityProperties;
import com.flavors.platform.security.ProblemDetailSecurityHandler;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import tools.jackson.databind.json.JsonMapper;

/**
 * What the platform's auto-configuration provides in the real app and a {@code @WebMvcTest} slice does not:
 * properties, the 401/403 handler, and a decoder (these tests authenticate with Spring's {@code user(...)} /
 * {@code authentication(...)} post-processors, so no real token is ever decoded).
 */
@TestConfiguration(proxyBeanMethods = false)
// A slice also loads servlet filters, and identity's internal-API filter reads these properties.
@EnableConfigurationProperties(IdentityProperties.class)
public class WebSliceConfig {

    @Bean
    PlatformSecurityProperties platformSecurityProperties() {
        return new PlatformSecurityProperties(null, null, null, null);
    }

    @Bean
    ProblemDetailSecurityHandler problemDetailSecurityHandler(JsonMapper jsonMapper) {
        return new ProblemDetailSecurityHandler(jsonMapper);
    }

    @Bean
    JwtDecoder jwtDecoder() {
        return token -> {
            throw new BadJwtException("No real tokens in web-slice tests");
        };
    }
}
