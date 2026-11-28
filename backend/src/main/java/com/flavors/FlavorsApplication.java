package com.flavors;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.AutoConfigurationExcludeFilter;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.TypeExcludeFilter;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.FilterType;

/**
 * The scan is the default one ({@code @SpringBootApplication}'s), plus one exclusion: the shared platform
 * library ({@code com.flavors.platform}, from libs/) sits under this package, but it wires itself in through
 * auto-configuration, and this application switches most of it off (see {@code spring.autoconfigure.exclude}
 * in application.yml). Scanning it would register its configuration classes anyway.
 */
@SpringBootApplication
@ComponentScan(excludeFilters = {
        @ComponentScan.Filter(type = FilterType.CUSTOM, classes = TypeExcludeFilter.class),
        @ComponentScan.Filter(type = FilterType.CUSTOM, classes = AutoConfigurationExcludeFilter.class),
        @ComponentScan.Filter(type = FilterType.REGEX, pattern = "com\\.flavors\\.platform\\..*")})
public class FlavorsApplication {

    public static void main(String[] args) {
        SpringApplication.run(FlavorsApplication.class, args);
    }
}
