package com.flavors.support;

import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

public final class CreatorFixtures {

    private CreatorFixtures() {
    }

    public static long newUser(JdbcTemplate jdbc, String role) {
        return jdbc.queryForObject("""
                INSERT INTO app_user (email, password_hash, role) VALUES (?, 'test-only', ?) RETURNING id
                """, Long.class, UUID.randomUUID() + "@test.local", role);
    }
}
