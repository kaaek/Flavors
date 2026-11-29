package com.flavors.service.impl;

import static org.assertj.core.api.Assertions.assertThat;

import com.flavors.TestcontainersConfiguration;
import com.flavors.dto.ClaimRequest;
import com.flavors.dto.ClaimResponse;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@SpringBootTest
@Import(TestcontainersConfiguration.class)
class OfferClaimServiceIT {
    @Autowired
    OfferClaimService claims;

    @Autowired
    JdbcTemplate jdbc;

    @DynamicPropertySource
    static void claimKeys(DynamicPropertyRegistry registry) {
        registry.add("flavors.claim.encryption-key", () -> OfferClaimServiceTest.testKey(1));
        registry.add("flavors.claim.lookup-key", () -> OfferClaimServiceTest.testKey(2));
    }

    @Test
    void simultaneousClaimsShareOneCodeAndStoreOnlyEncryptedPhoneAndKeyedLookup() throws Exception {
        long offerId = liveOffer();
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(() -> {
                start.await();
                return claims.claim(offerId, new ClaimRequest("+1 (202) 555-0123", true));
            });
            var second = pool.submit(() -> {
                start.await();
                return claims.claim(offerId, new ClaimRequest("+12025550123", true));
            });
            start.countDown();
            var firstClaim = first.get(20, TimeUnit.SECONDS);
            assertThat(second.get(20, TimeUnit.SECONDS).qrToken()).isEqualTo(firstClaim.qrToken());
            assertThat(claims.get(firstClaim.qrToken()).offer().restaurant()).isEqualTo("Diner Burgers");
            assertThat(claims.get(firstClaim.qrToken()).status()).isEqualTo(ClaimResponse.Status.UNUSED);
            jdbc.update("UPDATE offer_claim SET status = 'REDEEMED' WHERE offer_id = ?", offerId);
            assertThat(claims.get(firstClaim.qrToken()).status()).isEqualTo(ClaimResponse.Status.REDEEMED);
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM offer_claim WHERE offer_id = ?", Long.class, offerId))
                .isEqualTo(1);
        byte[] ciphertext = jdbc.queryForObject("SELECT phone_enc FROM offer_claim WHERE offer_id = ?", byte[].class,
                offerId);
        assertThat(new String(ciphertext, StandardCharsets.UTF_8)).doesNotContain("+12025550123");
        assertThat(jdbc.queryForObject("SELECT phone_hash FROM offer_claim WHERE offer_id = ?", String.class, offerId))
                .matches("[a-f0-9]{64}");
    }

    private long liveOffer() {
        long brand = user("BRAND");
        jdbc.update("""
                INSERT INTO brand (user_id, business_name, contact_person, phone)
                VALUES (?, 'Diner Burgers', 'Contact', '+12025550123')
                """, brand);
        long creator = user("CREATOR");
        jdbc.update("""
                INSERT INTO creator_profile (user_id, display_name, food_category, location, price_min_cents,
                    price_max_cents, verification_status, storefront_slug)
                VALUES (?, 'Creator', 'Burgers', 'Beirut', 1000, 5000, 'APPROVED', ?)
                """, creator, "claim-test-" + creator);
        long campaign = jdbc.queryForObject("""
                INSERT INTO campaign (brand_id, creator_id, name, status, price_offered_cents, start_date, last_posting_date)
                VALUES (?, ?, 'Offer claim test', 'ACTIVE', 25000, current_date, current_date + 7) RETURNING id
                """, Long.class, brand, creator);
        return jdbc.queryForObject("""
                INSERT INTO offer (campaign_id, discount_percent, expires_at)
                VALUES (?, 20, now() + interval '7 days') RETURNING id
                """, Long.class, campaign);
    }

    private long user(String role) {
        return jdbc.queryForObject("""
                INSERT INTO app_user (email, password_hash, role, status)
                VALUES (?, 'hash', ?, 'ACTIVE') RETURNING id
                """, Long.class, UUID.randomUUID() + "@example.com", role);
    }
}
