package com.flavors;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * The proof service (EEC-95 P2a): delivery proof submission and evidence storage, moved out of the monolith. Package
 * names are those of the monolith ({@code com.flavors.proof}, {@code com.flavors.exception}).
 *
 * <p>The packages are listed instead of scanning {@code com.flavors}, because the platform library
 * ({@code com.flavors.platform}) wires itself in through auto-configuration and must not be scanned twice.
 */
@SpringBootApplication(scanBasePackages = {"com.flavors.proof", "com.flavors.exception", "com.flavors.config"})
@EnableScheduling
public class ProofApplication {

    public static void main(String[] args) {
        SpringApplication.run(ProofApplication.class, args);
    }
}
