package com.flavors.repository;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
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

    /** The names of these branches by id, for the brand's redemption details (EEC-51). Unknown ids are left out. */
    public Map<Long, String> branchNames(Collection<Long> branchIds) {
        if (branchIds.isEmpty()) {
            return Map.of();
        }
        return new NamedParameterJdbcTemplate(jdbc).query("SELECT id, name FROM branch WHERE id IN (:ids)",
                        Map.of("ids", branchIds),
                        (row, index) -> new Branch(row.getLong("id"), row.getString("name"), null))
                .stream().collect(Collectors.toMap(Branch::id, Branch::name));
    }

    public Optional<String> businessName(long brandId) {
        return jdbc.query("SELECT business_name FROM brand WHERE user_id = ?",
                (row, index) -> row.getString("business_name"), brandId).stream().findFirst();
    }

    public boolean ownsBranch(long brandId, long branchId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM branch WHERE brand_id = ? AND id = ?)",
                Boolean.class, brandId, branchId));
    }

    public boolean isActiveBrand(long brandId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (
                    SELECT 1 FROM brand b JOIN app_user u ON u.id = b.user_id
                    WHERE b.user_id = ? AND u.role = 'BRAND' AND u.status = 'ACTIVE'
                )
                """, Boolean.class, brandId));
    }

    public record Branch(long id, String name, String location) {
    }
}
