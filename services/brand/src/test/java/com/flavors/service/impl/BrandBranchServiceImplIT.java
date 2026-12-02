package com.flavors.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.flavors.TestcontainersConfiguration;
import com.flavors.dto.BranchRegistrationRequest;
import com.flavors.exception.DuplicateBranchException;
import com.flavors.repository.BranchRepository;
import com.flavors.service.BrandBranchService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import com.flavors.support.BrandFixtures;

@Import(TestcontainersConfiguration.class)
@SpringBootTest
class BrandBranchServiceImplIT {

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    BrandBranchService brandBranches;

    @Autowired
    BranchRepository branches;

    @Test
    void addsAnotherBranchUnderTheExistingBrandAccount() {
        long brandId = BrandFixtures.brand(jdbc, "Karim's Kitchen", null, null);

        var added = brandBranches.add(brandId, new BranchRegistrationRequest("Jounieh", "Keserwan"));

        assertThat(added.id()).isNotNull();
        assertThat(brandBranches.list(brandId)).extracting("name")
                .containsExactly("Hamra", "Jounieh");
        assertThat(branches.findByBrandId(brandId)).hasSize(2);
    }

    @Test
    void refusesABranchWithTheSameNameAndLocationIgnoringCaseAndSpaces() {
        long brandId = BrandFixtures.brand(jdbc, "Karim's Kitchen", null, null);

        assertThatThrownBy(() -> brandBranches.add(brandId, new BranchRegistrationRequest(" hamra ", "BEIRUT ")))
                .isInstanceOf(DuplicateBranchException.class);

        assertThat(branches.findByBrandId(brandId)).hasSize(1);
    }

    @Test
    void anotherBrandMayUseTheSameBranchNameAndLocation() {
        long first = BrandFixtures.brand(jdbc, "Karim's Kitchen", null, null);
        long second = BrandFixtures.brand(jdbc, "Layla's Place", null, null);

        brandBranches.add(first, new BranchRegistrationRequest("Jounieh", "Keserwan"));
        brandBranches.add(second, new BranchRegistrationRequest("Jounieh", "Keserwan"));

        assertThat(branches.findByBrandId(first)).hasSize(2);
        assertThat(branches.findByBrandId(second)).hasSize(2);
    }
}
