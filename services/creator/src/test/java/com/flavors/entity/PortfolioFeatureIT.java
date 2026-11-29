package com.flavors.entity;

import static com.flavors.support.CreatorFixtures.newUser;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.flavors.TestcontainersConfiguration;
import com.flavors.creator.CreatorApplication;
import com.flavors.repository.CreatorProfileRepository;
import com.flavors.repository.PortfolioFeatureRepository;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

/** Checks PortfolioFeature against the V6 table and its campaign reference. */
@Import(TestcontainersConfiguration.class)
@SpringBootTest(classes = CreatorApplication.class)
class PortfolioFeatureIT {

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    CreatorProfileRepository profiles;

    @Autowired
    PortfolioFeatureRepository features;

    private long newCreator() {
        long id = newUser(jdbc, "CREATOR");
        profiles.save(new CreatorProfile(id, "Lara", "Burgers", "Beirut", 1000, 5000));
        return id;
    }

    private long newBrand() {
        long id = newUser(jdbc, "BRAND");
        jdbc.update("INSERT INTO brand (user_id, business_name, contact_person, phone) VALUES (?, 'Burger Co', 'Karim', '70000000')", id);
        return id;
    }

    /** Inserts a campaign that satisfies the V3 checks for a non-draft status. */
    private long newCampaign(long brand, long creator, String status) {
        return jdbc.queryForObject("""
                INSERT INTO campaign (brand_id, creator_id, name, status, price_offered_cents, agreed_price_cents,
                                      start_date, last_posting_date)
                VALUES (?, ?, 'Summer burgers', ?, 50000, 50000, current_date - 10, current_date - 3)
                RETURNING id
                """, Long.class, brand, creator, status);
    }

    @Test
    void savesAndReadsAFeaturedCampaign() {
        long creator = newCreator();
        long campaign = newCampaign(newBrand(), creator, "COMPLETED");

        features.save(new PortfolioFeature(campaign, creator));

        List<PortfolioFeature> featured = features.findByCreatorId(creator);
        assertThat(featured).hasSize(1);
        assertThat(featured.get(0).getCampaignId()).isEqualTo(campaign);
        assertThat(featured.get(0).getCreatedAt()).isNotNull();
    }

    @Test
    void findsOnlyTheFeaturesOfThatCreator() {
        long lara = newCreator();
        long other = newCreator();
        long brand = newBrand();
        features.save(new PortfolioFeature(newCampaign(brand, lara, "COMPLETED"), lara));
        features.save(new PortfolioFeature(newCampaign(brand, other, "COMPLETED"), other));

        assertThat(features.findByCreatorId(lara)).hasSize(1);
        assertThat(features.findByCreatorId(other)).hasSize(1);
    }

    // The same campaign twice must fail on the primary key, not be treated as an update.
    @Test
    void featuringTheSameCampaignTwiceViolatesThePrimaryKey() {
        long creator = newCreator();
        long campaign = newCampaign(newBrand(), creator, "COMPLETED");
        features.saveAndFlush(new PortfolioFeature(campaign, creator));

        assertThatThrownBy(() -> features.saveAndFlush(new PortfolioFeature(campaign, creator)))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThat(features.findByCreatorId(creator)).hasSize(1);
    }
}