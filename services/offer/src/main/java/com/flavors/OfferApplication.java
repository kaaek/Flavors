package com.flavors;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/** The platform wires itself by auto-configuration; only scan the offer slice here. */
@SpringBootApplication(scanBasePackages = {
        "com.flavors.config", "com.flavors.controller", "com.flavors.service",
        "com.flavors.mapper", "com.flavors.repository", "com.flavors.exception"})
public class OfferApplication {

    public static void main(String[] args) {
        SpringApplication.run(OfferApplication.class, args);
    }
}
