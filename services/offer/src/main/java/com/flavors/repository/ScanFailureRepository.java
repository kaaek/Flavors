package com.flavors.repository;

import com.flavors.entity.OfferClaim;
import com.flavors.exception.ScanRejectedException.Reason;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.HexFormat;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class ScanFailureRepository {
    private final JdbcTemplate jdbc;

    public ScanFailureRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void record(long brandId, Long branchId, String token, Long billCents, Reason reason, Instant now) {
        jdbc.update("""
                INSERT INTO scan_failure (brand_id, branch_id, qr_token, bill_cents, reason, created_at)
                VALUES (?, ?, ?, ?, ?, ?)
                """, brandId, branchId, fingerprint(token), billCents, reason.name(), Timestamp.from(now));
    }

    private static String fingerprint(String token) {
        // Malformed input may contain unrelated private data. Only fingerprint tokens with the issued shape.
        if (!OfferClaim.isQrToken(token)) {
            return "";
        }
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
