package com.flavors.repository;

import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Read-only access to the brand service's data until its database is separated. */
@Repository
public class OfferBrandReader {

    private final JdbcTemplate jdbc;

    public OfferBrandReader(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<Branch> branches(long brandId) {
        return jdbc.query("SELECT id, name, location FROM branch WHERE brand_id = ? ORDER BY id",
                (row, index) -> new Branch(row.getLong("id"), row.getString("name"), row.getString("location")),
                brandId);
    }

    public Optional<String> businessName(long brandId) {
        return jdbc.query("SELECT business_name FROM brand WHERE user_id = ?",
                (row, index) -> row.getString("business_name"), brandId).stream().findFirst();
    }

    public record Branch(long id, String name, String location) {
    }
}
