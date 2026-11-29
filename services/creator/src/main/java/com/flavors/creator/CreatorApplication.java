package com.flavors.creator;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.persistence.autoconfigure.EntityScan;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;

@SpringBootApplication(scanBasePackages = {
        "com.flavors.creator", "com.flavors.repository", "com.flavors.controller",
        "com.flavors.service", "com.flavors.exception", "com.flavors.mapper",
        "com.flavors.config", "com.flavors.client"
})
@EntityScan("com.flavors.entity")
@EnableJpaRepositories("com.flavors.repository")
public class CreatorApplication {

    public static void main(String[] args) {
        SpringApplication.run(CreatorApplication.class, args);
    }
}
