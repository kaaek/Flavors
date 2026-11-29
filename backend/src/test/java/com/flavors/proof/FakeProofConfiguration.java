package com.flavors.proof;

import com.flavors.campaign.api.CampaignFacade;
import com.flavors.proof.api.ProofFacade;
import com.flavors.proof.repository.ProofSubmissionRepository;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Replaces the HTTP client of the proof service with {@link DbProofFacade} in every test context with a database, and
 * offers {@link TestProofSubmitter} for tests that need a submitted proof.
 */
@TestConfiguration(proxyBeanMethods = false)
public class FakeProofConfiguration {

    @Bean
    @Primary
    ProofFacade dbProofFacade(ProofSubmissionRepository submissions) {
        return new DbProofFacade(submissions);
    }

    @Bean
    TestProofSubmitter testProofSubmitter(JdbcTemplate jdbc, CampaignFacade campaigns) {
        return new TestProofSubmitter(jdbc, campaigns);
    }
}
