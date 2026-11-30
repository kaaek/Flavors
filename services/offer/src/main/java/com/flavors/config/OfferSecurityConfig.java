package com.flavors.config;

import com.flavors.contracts.internal.v1.InternalOffersV1;
import com.flavors.platform.security.PlatformJwt;
import com.flavors.platform.security.PlatformSecurityConfiguration;
import com.flavors.platform.security.PlatformSecurityProperties;
import com.flavors.platform.security.ProblemDetailSecurityHandler;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.web.SecurityFilterChain;

@Configuration(proxyBeanMethods = false)
public class OfferSecurityConfig {

    @Bean
    SecurityFilterChain offerSecurityFilterChain(HttpSecurity http, PlatformSecurityProperties properties,
                                                ProblemDetailSecurityHandler errors, JwtDecoder jwtDecoder)
            throws Exception {
        PlatformSecurityConfiguration.configure(http, properties, errors, jwtDecoder,
                new PlatformSecurityConfiguration.Options(PlatformJwt.converter(),
                        // These reads check the internal key in the controller instead of using a user token.
                        auth -> auth.requestMatchers(HttpMethod.GET, InternalOffersV1.STOREFRONT_PATH,
                                InternalOffersV1.REDEMPTION_TOTALS_PATH,
                                InternalOffersV1.REDEMPTION_DETAILS_PATH).permitAll(),
                        false));
        return http.build();
    }
}
