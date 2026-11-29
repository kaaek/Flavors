package com.flavors.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.flavors.TestcontainersConfiguration;
import com.flavors.client.StorefrontOfferClient;
import com.flavors.creator.CreatorApplication;
import com.flavors.dto.CreatorSearchCriteria;
import com.flavors.dto.CreatorSearchResult;
import com.flavors.exception.StorefrontNotFoundException;
import com.flavors.service.CreatorSearchService;
import com.flavors.support.CreatorFixtures;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Transactional;

/**
 * TC-F21.1.3 (EEC-56): an approved creator is on her public storefront and in the brands' search until an admin
 * suspends her; from then on both hide her (FR-F21.2). Identity's suspension only sets {@code app_user.status}, so
 * this test makes the same change and checks the two places that read it. The offer boundary is mocked, as in
 * {@link StorefrontServiceIT}.
 */
@Import(TestcontainersConfiguration.class)
@SpringBootTest(classes = CreatorApplication.class)
@Transactional
class CreatorSuspensionIT {

    @Autowired JdbcTemplate jdbc;
    @Autowired StorefrontService storefront;
    @Autowired CreatorSearchService search;
    @PersistenceContext EntityManager entityManager;
    @MockitoBean StorefrontOfferClient offers;

    @Test
    void suspendingAnApprovedCreatorHidesHerStorefrontAndHerSearchListing() {
        String town = "zq" + UUID.randomUUID().toString().replace("-", "").replaceAll("[0-9]", "") + "xk";
        long creator = CreatorFixtures.newUser(jdbc, "CREATOR");
        String slug = "lara-" + creator;
        jdbc.update("""
                INSERT INTO creator_profile (user_id, display_name, bio, food_category, location,
                    price_min_cents, price_max_cents, verification_status, storefront_slug)
                VALUES (?, 'Lara', 'I eat for a living.', 'Burgers', ?, 0, 1000, 'APPROVED', ?)
                """, creator, town, slug);
        long brand = CreatorFixtures.newUser(jdbc, "BRAND");
        jdbc.update("INSERT INTO brand (user_id, business_name, contact_person, phone) VALUES (?, 'B', 'P', '1')",
                brand);

        assertThat(storefront.publicStorefront(slug).displayName()).isEqualTo("Lara");
        assertThat(foundIn(town, brand)).containsExactly(creator);

        // The row change identity's suspension makes (AppUserRepository.changeStatus).
        jdbc.update("UPDATE app_user SET status = 'SUSPENDED' WHERE id = ?", creator);
        entityManager.clear();

        assertThatThrownBy(() -> storefront.publicStorefront(slug))
                .isInstanceOf(StorefrontNotFoundException.class);
        assertThat(foundIn(town, brand)).isEmpty();
    }

    private List<Long> foundIn(String town, long brand) {
        var criteria = new CreatorSearchCriteria(null, town, null, null, null, null, null, null, null, null, null,
                null, null, null);
        return search.search(brand, criteria).items().stream().map(CreatorSearchResult::creatorId).toList();
    }
}
