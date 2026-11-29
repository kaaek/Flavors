package com.flavors.payment.staging;

import com.flavors.dto.CurrentUser;
import com.flavors.enums.Role;
import com.flavors.platform.security.PlatformSecurityConfiguration;
import com.flavors.platform.security.PlatformSecurityProperties;
import com.flavors.platform.security.ProblemDetailSecurityHandler;
import jakarta.servlet.DispatcherType;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.web.SecurityFilterChain;

@Configuration(proxyBeanMethods = false)
public class PaymentSecurityConfig {

    @Bean
    SecurityFilterChain paymentSecurityFilterChain(HttpSecurity http, PlatformSecurityProperties properties,
                                                   ProblemDetailSecurityHandler errors, JwtDecoder jwtDecoder)
            throws Exception {
        PlatformSecurityConfiguration.configure(http, properties, errors, jwtDecoder,
                new PlatformSecurityConfiguration.Options(jwt -> {
                    var claims = com.flavors.platform.security.CurrentUser.fromJwt(jwt);
                    var user = new CurrentUser(claims.id(), claims.email(), Role.valueOf(claims.role().name()),
                            null, true);
                    return UsernamePasswordAuthenticationToken.authenticated(user, null, claims.authorities());
                }, auth -> auth.dispatcherTypeMatchers(DispatcherType.ERROR).permitAll(), false));
        return http.build();
    }
}
