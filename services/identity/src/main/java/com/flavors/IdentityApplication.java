package com.flavors;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * The identity service (EEC-95 P1a): accounts, login, JWT issuing, refresh tokens, password reset, admin MFA.
 *
 * <p>The code moved here from the monolith keeps its package names ({@code com.flavors.controller},
 * {@code com.flavors.service}, ...), so the scan lists them explicitly instead of this class's own package. The
 * platform library ({@code com.flavors.platform}) wires itself in through auto-configuration and is deliberately
 * not scanned. Entity and repository scanning is in {@code com.flavors.identity.JpaConfig}, so that
 * {@code @WebMvcTest} slices (which skip {@code @Configuration} classes found by scanning) start without JPA.
 */
@SpringBootApplication(scanBasePackages = {
        "com.flavors.identity", "com.flavors.config", "com.flavors.controller", "com.flavors.dto",
        "com.flavors.exception", "com.flavors.mapper", "com.flavors.service"})
public class IdentityApplication {

    public static void main(String[] args) {
        SpringApplication.run(IdentityApplication.class, args);
    }
}
