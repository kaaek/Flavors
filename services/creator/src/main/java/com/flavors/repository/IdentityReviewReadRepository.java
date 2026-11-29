package com.flavors.repository;

import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Temporary read-only access to the email shown in creator review details. */
@Repository
public class IdentityReviewReadRepository {

    private final JdbcTemplate jdbc;

    public IdentityReviewReadRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<String> findEmail(long userId) {
        return jdbc.query("SELECT email FROM app_user WHERE id = ?", (row, index) -> row.getString(1), userId)
                .stream().findFirst();
    }
}
