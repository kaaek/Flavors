package com.flavors.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.flavors.FakeIdentityConfiguration;
import com.flavors.TestcontainersConfiguration;
import com.flavors.dto.CreatorRegistrationRequest;
import com.flavors.dto.CreatorRegistrationResponse;
import com.flavors.dto.SocialAccountRegistrationRequest;
import com.flavors.platform.security.Role;
import com.flavors.enums.VerificationStatus;
import com.flavors.exception.DuplicateEmailException;
import com.flavors.exception.IdentityUnavailableException;
import com.flavors.exception.ValidationFailedException;
import com.flavors.creator.CreatorApplication;
import com.flavors.repository.CreatorProfileRepository;
import com.flavors.repository.SocialAccountRepository;
import com.flavors.service.CreatorRegistrationService;
import com.flavors.service.CreatorStatusService;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.security.crypto.password.PasswordEncoder;

@Import({TestcontainersConfiguration.class, FakeIdentityConfiguration.class})
@SpringBootTest(classes = CreatorApplication.class)
class CreatorRegistrationServiceImplIT {

    @Autowired
    CreatorRegistrationService registration;

    @Autowired
    CreatorStatusService statuses;

    @Autowired
    CreatorProfileRepository creators;

    @Autowired
    SocialAccountRepository socialAccounts;

    @Autowired
    FakeIdentityConfiguration.FakeIdentity identity;

    // Identity hashes the password (the real service uses the same delegating BCrypt encoder).
    final PasswordEncoder passwordEncoder = PasswordEncoderFactories.createDelegatingPasswordEncoder();

    @Autowired
    JdbcTemplate jdbc;

    @BeforeEach
    void resetIdentity() {
        identity.activationAttempts = 0;
        identity.activationFailures = 0;
        identity.suspendOnActivation = false;
        identity.pendingDeleteUnavailable = false;
        identity.failureLosesAnswerOnly = false;
        identity.deleted.clear();
    }

    @Test // TC-F19.1.1
    void createsAPendingCreatorInTheAdminQueue() {
        String email = UUID.randomUUID() + "@example.com";

        CreatorRegistrationResponse response = registration.register(request(email, 10_000, 30_000, social()));

        assertThat(response.role()).isEqualTo(Role.CREATOR);
        assertThat(response.verificationStatus()).isEqualTo(VerificationStatus.PENDING_APPROVAL);
        var user = jdbc.queryForMap("SELECT status, password_hash FROM app_user WHERE id = ?", response.id());
        assertThat(user.get("status")).isEqualTo("ACTIVE");
        assertThat(passwordEncoder.matches("correct horse", (String) user.get("password_hash"))).isTrue();
        var profile = creators.findById(response.id()).orElseThrow();
        assertThat(profile.getVerificationStatus()).isEqualTo(VerificationStatus.PENDING_APPROVAL);
        assertThat(profile.getStorefrontSlug()).isNull(); // no storefront until approved (FR-F19.4)
        assertThat(profile.getBio()).isEqualTo("I eat for a living.");
        assertThat(socialAccounts.findByCreatorId(response.id())).hasSize(1);
        assertThat(statuses.statusOf(response.id()).verificationStatus()).isEqualTo(VerificationStatus.PENDING_APPROVAL);
        assertThat(jdbc.queryForObject(
                """
                SELECT count(*) FROM audit_log
                WHERE action = 'CREATOR_REGISTERED' AND entity_type = 'app_user' AND entity_id = ?
                    AND actor_user_id IS NULL AND actor_label = 'system'
                    AND details ->> 'socialAccountCount' = '1'
                """,
                Integer.class, response.id())).isEqualTo(1);
    }

    @Test // TC-F19.1.3
    void duplicateEmailCreatesNoSecondAccount() {
        String email = UUID.randomUUID() + "@example.com";
        registration.register(request(email, 10_000, 30_000, social()));

        assertThatThrownBy(() -> registration.register(request(email.toUpperCase(), 10_000, 30_000, social())))
                .isInstanceOf(DuplicateEmailException.class);

        assertThat(jdbc.queryForObject("SELECT count(*) FROM app_user WHERE lower(email) = lower(?)",
                Integer.class, email)).isEqualTo(1);
    }

    @Test // TC-F19.1.4
    void minimumPriceAboveMaximumCreatesNoAccount() {
        String email = UUID.randomUUID() + "@example.com";

        assertThatThrownBy(() -> registration.register(request(email, 30_000, 10_000, social())))
                .isInstanceOf(ValidationFailedException.class)
                .hasMessage("Minimum price can't be above the maximum price.");

        assertThat(userCount(email)).isZero();
    }

    @Test // TC-F19.1.5
    void noSocialAccountCreatesNoAccount() {
        String email = UUID.randomUUID() + "@example.com";

        assertThatThrownBy(() -> registration.register(request(email, 10_000, 30_000, List.of())))
                .isInstanceOf(ValidationFailedException.class)
                .hasMessage("Connect at least one social account.");

        assertThat(userCount(email)).isZero();
    }

    @Test
    void aSocialAccountAlreadyUsedByAnotherCreatorRollsEverythingBack() {
        List<SocialAccountRegistrationRequest> shared = social();
        registration.register(request(UUID.randomUUID() + "@example.com", 10_000, 30_000, shared));
        String second = UUID.randomUUID() + "@example.com";

        assertThatThrownBy(() -> registration.register(request(second, 10_000, 30_000, shared)))
                .isInstanceOf(ValidationFailedException.class)
                .hasMessage("This social account is already connected to another creator.");

        assertThat(userCount(second)).isZero();
        assertThat(creators.findById(identity.lastCreatedId)).isEmpty();
        assertThat(socialAccounts.findByCreatorId(identity.lastCreatedId)).isEmpty();
        assertThat(identity.deleted).containsExactly(identity.lastCreatedId);
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM audit_log WHERE action = 'CREATOR_REGISTERED' AND entity_id = ?
                """, Integer.class, identity.lastCreatedId)).isZero();
    }

    @Test
    void twoActivationFailuresCleanUpTheProfileAndAllowRegistrationWithTheSameEmail() {
        String email = UUID.randomUUID() + "@example.com";
        identity.activationFailures = 2;

        assertThatThrownBy(() -> registration.register(request(email, 1000, 2000, social())))
                .isInstanceOf(IdentityUnavailableException.class);

        assertThat(userCount(email)).isZero();
        assertThat(identity.activationAttempts).isEqualTo(2);
        long failedUserId = identity.lastCreatedId;
        assertThat(identity.deleted).containsExactly(failedUserId);
        assertThat(creators.findById(failedUserId)).isEmpty();
        assertThat(socialAccounts.findByCreatorId(failedUserId)).isEmpty();
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM audit_log WHERE action = 'CREATOR_REGISTERED' AND entity_id = ?
                """, Integer.class, failedUserId)).isOne();

        var response = registration.register(request(email, 1000, 2000, social()));
        assertThat(response.id()).isNotEqualTo(failedUserId);
    }

    @Test
    void anAccountThatIsActiveDespiteLostAnswersKeepsItsProfile() {
        String email = UUID.randomUUID() + "@example.com";
        identity.activationFailures = 2;
        identity.failureLosesAnswerOnly = true;

        var response = registration.register(request(email, 1000, 2000, social()));

        assertThat(jdbc.queryForObject("SELECT count(*) FROM creator_profile WHERE user_id = ?", Integer.class,
                response.id())).isOne();
        assertThat(jdbc.queryForObject("SELECT status FROM app_user WHERE id = ?", String.class, response.id())).isEqualTo("ACTIVE");
        assertThat(identity.activationAttempts).isEqualTo(2);
        assertThat(identity.deleted).isEmpty();
    }

    @Test
    void firstLostActivationResponseIsRetried() {
        identity.activationFailures = 1;
        identity.failureLosesAnswerOnly = true;
        var response = registration.register(request(UUID.randomUUID() + "@example.com", 1000, 2000, social()));

        assertThat(identity.activationAttempts).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT status FROM app_user WHERE id = ?", String.class, response.id()))
                .isEqualTo("ACTIVE");
        assertThat(identity.deleted).isEmpty();
    }

    @Test
    void nonActiveAccountTriggersCompensationEvenIfIdentityWillNotDeleteIt() {
        identity.activationFailures = 2;
        identity.suspendOnActivation = true;
        String email = UUID.randomUUID() + "@example.com";

        assertThatThrownBy(() -> registration.register(request(email, 1000, 2000, social())))
                .isInstanceOf(IdentityUnavailableException.class);
        assertThat(creators.findById(identity.lastCreatedId)).isEmpty();
        assertThat(socialAccounts.findByCreatorId(identity.lastCreatedId)).isEmpty();
        assertThat(identity.deleted).containsExactly(identity.lastCreatedId);
        assertThat(jdbc.queryForObject("SELECT status FROM app_user WHERE id = ?", String.class, identity.lastCreatedId))
                .isEqualTo("SUSPENDED");
    }

    @Test
    void localCleanupCommitsEvenIfIdentityCannotDeleteThePendingAccount() {
        identity.activationFailures = 2;
        identity.pendingDeleteUnavailable = true;
        String email = UUID.randomUUID() + "@example.com";

        assertThatThrownBy(() -> registration.register(request(email, 1000, 2000, social())))
                .isInstanceOf(IdentityUnavailableException.class)
                .hasMessage("Activation failed");
        assertThat(creators.findById(identity.lastCreatedId)).isEmpty();
        assertThat(socialAccounts.findByCreatorId(identity.lastCreatedId)).isEmpty();
        assertThat(identity.activationAttempts).isEqualTo(2);
        assertThat(identity.deleted).containsExactly(identity.lastCreatedId);
        assertThat(jdbc.queryForObject("SELECT status FROM app_user WHERE id = ?", String.class, identity.lastCreatedId))
                .isEqualTo("PENDING_PROFILE");
    }

    private int userCount(String email) {
        return jdbc.queryForObject("SELECT count(*) FROM app_user WHERE lower(email) = lower(?)", Integer.class, email);
    }

    private static List<SocialAccountRegistrationRequest> social() {
        return List.of(new SocialAccountRegistrationRequest("instagram", "lara." + UUID.randomUUID()));
    }

    private static CreatorRegistrationRequest request(String email, long min, long max,
                                                      List<SocialAccountRegistrationRequest> accounts) {
        return new CreatorRegistrationRequest("Lara", email, "correct horse", "Street food", "Beirut",
                min, max, "I eat for a living.", accounts);
    }
}
