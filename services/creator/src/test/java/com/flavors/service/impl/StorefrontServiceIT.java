package com.flavors.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.flavors.TestcontainersConfiguration;
import com.flavors.creator.CreatorApplication;
import com.flavors.dto.StorefrontResponse.LiveOffer;
import com.flavors.dto.StorefrontResponse.Location;
import com.flavors.repository.CreatorProfileRepository;
import com.flavors.repository.IdentityRegistrationReadRepository;
import com.flavors.repository.StorefrontReadRepository;
import com.flavors.support.CreatorFixtures;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Import(TestcontainersConfiguration.class)
@SpringBootTest(classes = CreatorApplication.class)
@Transactional
class StorefrontServiceIT {

    private static final Instant NOW = Instant.parse("2026-11-27T21:55:00Z");
    private static final Instant LOCAL_MIDNIGHT = Instant.parse("2026-11-27T22:00:00Z");

    @Autowired JdbcTemplate jdbc;
    @Autowired CreatorProfileRepository profiles;
    @Autowired IdentityRegistrationReadRepository users;
    @Autowired StorefrontReadRepository offers;
    @PersistenceContext EntityManager entityManager;

    private StorefrontService storefront;

    @BeforeEach
    void setClock() {
        storefront = new StorefrontService(profiles, users, offers, Clock.fixed(NOW, ZoneOffset.UTC),
                ZoneId.of("Asia/Beirut"));
    }

    @Test
    void storefrontReturnsOnlyEligibleOffersWithTheOriginalConditionsAndOrdering() {
        long creator = creator();
        long brand = brand("Burger House");
        long first = branch(brand, "Downtown");
        long second = branch(brand, "Hamra");
        long otherBrandBranch = branch(brand("Other restaurant"), "Private");

        long eligibleCampaign = campaign(brand, creator, "ACTIVE");
        long eligible = offer(eligibleCampaign, LOCAL_MIDNIGHT, 2);
        redeem(eligible, eligibleCampaign, creator, brand, first);
        long selected = offer(campaign(brand, creator, "ACTIVE"), LOCAL_MIDNIGHT, null);
        jdbc.update("""
                UPDATE offer SET all_branches = false, valid_days = 65, valid_from = TIME '12:30',
                    valid_to = TIME '14:05', min_purchase_cents = 1234, per_person_limit = 2 WHERE id = ?
                """, selected);
        jdbc.update("INSERT INTO offer_branch (offer_id, branch_id) VALUES (?, ?), (?, ?)",
                selected, second, selected, otherBrandBranch);

        long exhaustedCampaign = campaign(brand, creator, "ACTIVE");
        long exhausted = offer(exhaustedCampaign, LOCAL_MIDNIGHT, 1);
        redeem(exhausted, exhaustedCampaign, creator, brand, first);
        offer(campaign(brand, creator, "ACTIVE"), NOW.minusSeconds(1), null);
        offer(campaign(brand, creator, "ACTIVE"), NOW, null);
        offer(campaign(brand, creator, "COMPLETED"), LOCAL_MIDNIGHT, null);
        offer(campaign(brand, creator(), "ACTIVE"), LOCAL_MIDNIGHT, null);

        var page = storefront.publicStorefront("lara-" + creator);
        assertThat(page.displayName()).isEqualTo("Lara");
        assertThat(page.bio()).isEqualTo("I eat for a living.");
        assertThat(page.foodCategory()).isEqualTo("Burgers");
        assertThat(page.location()).isEqualTo("Beirut");
        assertThat(page.slug()).isEqualTo("lara-" + creator);
        assertThat(page.offers()).extracting(LiveOffer::id).containsExactly(selected, eligible);
        assertThat(page.offers().getFirst()).isEqualTo(new LiveOffer(
                selected, "Burger House", 20, LocalDate.of(2026, 11, 27),
                List.of(DayOfWeek.MONDAY, DayOfWeek.SUNDAY), "12:30", "14:05",
                1234, 2, List.of(new Location("Hamra", "Beirut"))));
        assertThat(page.offers().getLast().branches())
                .containsExactly(new Location("Downtown", "Beirut"), new Location("Hamra", "Beirut"));
        assertThat(page.offers().getLast().validDays()).containsExactly(DayOfWeek.values());
        assertThat(page.offers().getLast().validFrom()).isNull();
        assertThat(page.offers().getLast().validTo()).isNull();
        assertThat(storefront.ownStorefront(creator)).isEqualTo(page);
    }

    @Test
    void anApprovedCreatorWithNoLiveOffersStillHasAStorefront() {
        long creator = creator();
        offer(campaign(brand("Burger House"), creator, "ACTIVE"), NOW, null);

        var page = storefront.publicStorefront("lara-" + creator);
        assertThat(page.offers()).isEmpty();
        assertThat(storefront.ownStorefront(creator)).isEqualTo(page);
    }

    @Test
    void approvalActiveAccountAndPublishedSlugAreRequired() {
        long creator = creator();
        String slug = "lara-" + creator;
        assertMissing(() -> storefront.publicStorefront(slug.toUpperCase(Locale.ROOT)));
        jdbc.update("UPDATE app_user SET status = 'SUSPENDED' WHERE id = ?", creator);
        assertMissing(() -> storefront.publicStorefront(slug));
        assertMissing(() -> storefront.ownStorefront(creator));
        jdbc.update("UPDATE app_user SET status = 'PENDING_PROFILE' WHERE id = ?", creator);
        assertMissing(() -> storefront.publicStorefront(slug));
        jdbc.update("UPDATE app_user SET status = 'ACTIVE' WHERE id = ?", creator);
        jdbc.update("UPDATE creator_profile SET verification_status = 'PENDING_APPROVAL' WHERE user_id = ?", creator);
        entityManager.clear();
        assertMissing(() -> storefront.publicStorefront(slug));
        jdbc.update("UPDATE creator_profile SET verification_status = 'APPROVED', storefront_slug = NULL WHERE user_id = ?", creator);
        entityManager.clear();
        assertMissing(() -> storefront.ownStorefront(creator));
    }

    private static void assertMissing(Runnable read) {
        assertThatThrownBy(read::run).isInstanceOfSatisfying(ResponseStatusException.class, error -> {
            assertThat(error.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
            assertThat(error.getReason()).isEqualTo("Storefront not found");
        });
    }

    private long creator() {
        long id = CreatorFixtures.newUser(jdbc, "CREATOR");
        jdbc.update("""
                INSERT INTO creator_profile (user_id, display_name, bio, food_category, location,
                    price_min_cents, price_max_cents, verification_status, storefront_slug)
                VALUES (?, 'Lara', 'I eat for a living.', 'Burgers', 'Beirut', 0, 1000, 'APPROVED', ?)
                """, id, "lara-" + id);
        return id;
    }

    private long brand(String name) {
        long id = CreatorFixtures.newUser(jdbc, "BRAND");
        jdbc.update("INSERT INTO brand (user_id, business_name, contact_person, phone) VALUES (?, ?, 'Owner', '1')",
                id, name);
        return id;
    }

    private long branch(long brand, String name) {
        return jdbc.queryForObject(
                "INSERT INTO branch (brand_id, name, location) VALUES (?, ?, 'Beirut') RETURNING id",
                Long.class, brand, name);
    }

    private long campaign(long brand, long creator, String status) {
        return jdbc.queryForObject("""
                INSERT INTO campaign (brand_id, creator_id, name, status, price_offered_cents,
                    start_date, last_posting_date)
                VALUES (?, ?, 'Campaign', ?, 1000, current_date - 1, current_date + 1)
                RETURNING id
                """, Long.class, brand, creator, status);
    }

    private long offer(long campaign, Instant expiry, Integer cap) {
        return jdbc.queryForObject("""
                INSERT INTO offer (campaign_id, discount_percent, expires_at, max_redemptions)
                VALUES (?, 20, ?, ?) RETURNING id
                """, Long.class, campaign, OffsetDateTime.ofInstant(expiry, ZoneOffset.UTC), cap);
    }

    private void redeem(long offer, long campaign, long creator, long brand, long branch) {
        long claim = jdbc.queryForObject("""
                INSERT INTO offer_claim (offer_id, phone_enc, phone_hash, consent_at, qr_token, status)
                VALUES (?, ?, ?, now(), ?, 'REDEEMED') RETURNING id
                """, Long.class, offer, new byte[]{1}, UUID.randomUUID().toString().replace("-", ""),
                UUID.randomUUID().toString().replace("-", ""));
        jdbc.update("""
                INSERT INTO redemption (claim_id, offer_id, campaign_id, creator_id, brand_id, branch_id,
                    bill_cents, discount_cents) VALUES (?, ?, ?, ?, ?, ?, 1000, 200)
                """, claim, offer, campaign, creator, brand, branch);
    }
}
