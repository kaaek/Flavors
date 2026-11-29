package com.flavors.entity;

import static com.flavors.support.CreatorFixtures.newUser;
import static org.assertj.core.api.Assertions.assertThat;

import com.flavors.TestcontainersConfiguration;
import com.flavors.creator.CreatorApplication;
import com.flavors.enums.VerificationStatus;
import com.flavors.repository.CreatorProfileRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

/** Checks that the entity matches the V2 table: it saves, reloads and updates a real row. */
@Import(TestcontainersConfiguration.class)
@SpringBootTest(classes = CreatorApplication.class)
class CreatorProfileIT {

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    CreatorProfileRepository profiles;

    private long newCreatorUser() {
        return newUser(jdbc, "CREATOR");
    }

    @Test
    void savesAndReloadsAProfile() {
        long id = newCreatorUser();
        profiles.save(new CreatorProfile(id, "Lara", "Burgers", "Beirut", 1000, 5000));

        CreatorProfile loaded = profiles.findById(id).orElseThrow();

        assertThat(loaded.getDisplayName()).isEqualTo("Lara");
        assertThat(loaded.getPriceMinCents()).isEqualTo(1000);
        assertThat(loaded.getPriceMaxCents()).isEqualTo(5000);
        assertThat(loaded.getVerificationStatus()).isEqualTo(VerificationStatus.PENDING_APPROVAL);
        assertThat(loaded.getCreatedAt()).isNotNull();
    }

    @Test
    void savesAnEditedProfile() {
        long id = newCreatorUser();
        profiles.save(new CreatorProfile(id, "Lara", "Burgers", "Beirut", 1000, 5000));

        CreatorProfile lara = profiles.findById(id).orElseThrow();
        lara.updateDetails("I love burgers", "Desserts", "Sidon", 2000, 8000);
        profiles.saveAndFlush(lara);

        CreatorProfile reloaded = profiles.findById(id).orElseThrow();
        assertThat(reloaded.getBio()).isEqualTo("I love burgers");
        assertThat(reloaded.getFoodCategory()).isEqualTo("Desserts");
        assertThat(reloaded.getPriceMaxCents()).isEqualTo(8000);
    }
}