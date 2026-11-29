package com.flavors.repository;

import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Temporary read-only access to identity's app_user table in the shared database. */
@Repository
public class IdentityRegistrationReadRepository {

    private final JdbcTemplate jdbc;

    public IdentityRegistrationReadRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public boolean emailExists(String email) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM app_user WHERE upper(email) = upper(?))", Boolean.class, email));
    }

    public Optional<String> statusOf(long userId) {
        return jdbc.query("SELECT status FROM app_user WHERE id = ?", (rs, i) -> rs.getString(1), userId)
                .stream().findFirst();
    }
}
