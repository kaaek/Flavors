package com.flavors.identity;

import org.springframework.boot.persistence.autoconfigure.EntityScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.scheduling.annotation.EnableScheduling;

/** Where the moved entities and repositories live, and the scheduler for the pending-user sweeper. */
@Configuration(proxyBeanMethods = false)
@EntityScan("com.flavors.entity")
@EnableJpaRepositories("com.flavors.repository")
@EnableScheduling
class JpaConfig {
}
