package com.flavors.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.flavors.TestcontainersConfiguration;
import com.flavors.client.StorefrontOfferClient;
import com.flavors.creator.CreatorApplication;
import com.flavors.dto.StorefrontResponse;
import com.flavors.dto.StorefrontResponse.Location;
import com.flavors.support.CreatorFixtures;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import com.flavors.exception.StorefrontNotFoundException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/** DB-backed creator visibility with the external offer boundary mocked. Offer eligibility is tested by offer. */
@Import(TestcontainersConfiguration.class)
@SpringBootTest(classes = CreatorApplication.class)
@Transactional
class StorefrontServiceIT {
    @Autowired JdbcTemplate jdbc;
    @Autowired StorefrontService storefront;
    @PersistenceContext EntityManager entityManager;
    @MockitoBean StorefrontOfferClient offers;

    @Test
    void approvedCreatorStorefrontCombinesProfileWithOfferServiceResponse() {
        long creator = creator();
        var offer = new StorefrontResponse.LiveOffer(42L, "Burger House", 20,
                LocalDate.of(2030, 2, 1), List.of(), "12:30", "14:05", 1234, 2,
                List.of(new Location("Hamra", "Beirut")));
        when(offers.listLiveForCreator(creator)).thenReturn(List.of(offer));
        var page = storefront.publicStorefront("lara-" + creator);
        assertThat(page.displayName()).isEqualTo("Lara");
        assertThat(page.bio()).isEqualTo("I eat for a living.");
        assertThat(page.foodCategory()).isEqualTo("Burgers");
        assertThat(page.location()).isEqualTo("Beirut");
        assertThat(page.offers()).containsExactly(offer);
        assertThat(storefront.ownStorefront(creator)).isEqualTo(page);
    }

    @Test
    void approvedCreatorWithNoOffersGetsEmptyStorefront() {
        long creator = creator();
        assertThat(storefront.publicStorefront("lara-" + creator).offers()).isEmpty();
    }

    @Test
    void storefrontStopsExposingAnOfferWhenOfferServiceDropsItAfterCampaignRemoval() {
        long creator = creator();
        String slug = "lara-" + creator;
        var removed = new StorefrontResponse.LiveOffer(42L, "Burger House", 20,
                LocalDate.of(2030, 2, 1), List.of(), null, null, 0, 1, List.of());
        var remaining = new StorefrontResponse.LiveOffer(43L, "Pizza House", 15,
                LocalDate.of(2030, 2, 1), List.of(), null, null, 0, 1, List.of());
        // OfferServiceImplIT covers the shared campaign row changing from ACTIVE to REMOVED.
        when(offers.listLiveForCreator(creator)).thenReturn(List.of(removed, remaining)).thenReturn(List.of(remaining));

        assertThat(storefront.publicStorefront(slug).offers()).containsExactly(removed, remaining);
        assertThat(storefront.publicStorefront(slug).offers()).containsExactly(remaining);
        verify(offers, times(2)).listLiveForCreator(creator);
    }

    @Test
    void revokedOrUnapprovedCreatorsAreHiddenBeforeCallingOffers() {
        long creator = creator();
        String slug = "lara-" + creator;
        assertMissing(() -> storefront.publicStorefront(slug.toUpperCase(Locale.ROOT)));
        jdbc.update("UPDATE app_user SET status = 'SUSPENDED' WHERE id = ?", creator);
        assertMissing(() -> storefront.publicStorefront(slug));
        assertMissing(() -> storefront.ownStorefront(creator));
        jdbc.update("UPDATE app_user SET status = 'ACTIVE' WHERE id = ?", creator);
        jdbc.update("UPDATE creator_profile SET verification_status = 'PENDING_APPROVAL' WHERE user_id = ?", creator);
        entityManager.clear();
        assertMissing(() -> storefront.publicStorefront(slug));
        verifyNoInteractions(offers);
    }

    @Test
    void offerServiceFailureIsNotSilentlyConvertedToAnEmptyStorefront() {
        long creator = creator();
        when(offers.listLiveForCreator(creator))
                .thenThrow(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Offers unavailable"));
        assertThatThrownBy(() -> storefront.publicStorefront("lara-" + creator))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE));
    }

    private static void assertMissing(Runnable read) {
        assertThatThrownBy(read::run).isInstanceOf(StorefrontNotFoundException.class)
                .hasMessage("Storefront not found");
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
}
