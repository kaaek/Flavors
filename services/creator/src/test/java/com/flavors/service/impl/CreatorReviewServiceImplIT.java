package com.flavors.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.flavors.FakeIdentityConfiguration;
import com.flavors.TestcontainersConfiguration;
import com.flavors.creator.CreatorApplication;
import com.flavors.dto.CreatorRegistrationRequest;
import com.flavors.dto.CreatorReviewResponse;
import com.flavors.dto.SocialAccountRegistrationRequest;
import com.flavors.enums.VerificationStatus;
import com.flavors.exception.CreatorNotFoundException;
import com.flavors.exception.ReviewNotAllowedException;
import com.flavors.exception.ValidationFailedException;
import com.flavors.platform.security.PlatformJwt;
import com.flavors.repository.CreatorProfileRepository;
import com.flavors.service.CreatorRegistrationService;
import com.flavors.service.CreatorReviewService;
import com.flavors.service.CreatorStatusService;
import com.flavors.support.CreatorFixtures;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.transaction.support.TransactionTemplate;

@Import({TestcontainersConfiguration.class, FakeIdentityConfiguration.class})
@SpringBootTest(classes = CreatorApplication.class)
class CreatorReviewServiceImplIT {

    @Autowired
    CreatorReviewService reviews;

    @Autowired
    CreatorRegistrationService registration;

    @Autowired
    CreatorStatusService statuses;

    @Autowired
    CreatorProfileRepository creators;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    TransactionTemplate transaction;

    @Test
    void theQueueListsPendingCreators() {
        long creatorId = newCreator();

        assertThat(reviews.listPending()).extracting("id").contains(creatorId);
    }

    @Test // FR-F20.2
    void theAdminSeesRegistrationDetailsAndSocialAccounts() {
        long creatorId = newCreator();

        CreatorReviewResponse review = reviews.get(creatorId);

        assertThat(review.displayName()).isEqualTo("Lara");
        assertThat(review.email()).isEqualTo(
                jdbc.queryForObject("SELECT email FROM app_user WHERE id = ?", String.class, creatorId));
        assertThat(review.priceMinCents()).isEqualTo(10_000);
        assertThat(review.socialAccounts()).hasSize(1);
        assertThat(review.needsReconnection()).isFalse();
    }

    @Test // TC-F20.1.1
    void approvingVerifiesTheCreatorGivesAStorefrontAndStoresWhoAndWhen() {
        long creatorId = newCreator();
        long adminId = newAdmin();

        CreatorReviewResponse review = asAdmin(adminId, () -> reviews.approve(adminId, creatorId));

        assertThat(review.verificationStatus()).isEqualTo(VerificationStatus.APPROVED);
        var profile = creators.findById(creatorId).orElseThrow();
        assertThat(profile.getStorefrontSlug()).isEqualTo("lara-" + creatorId);
        assertThat(profile.getReviewedBy()).isEqualTo(adminId);
        assertThat(profile.getReviewedAt()).isNotNull();
        assertThat(reviews.listPending()).extracting("id").doesNotContain(creatorId);
        assertAudit("CREATOR_APPROVED", creatorId, adminId);
        assertThat(reviewsPublished(creatorId, "APPROVED")).isEqualTo(1);
        assertThatThrownBy(() -> asAdmin(adminId, () -> reviews.approve(adminId, creatorId)))
                .isInstanceOf(ReviewNotAllowedException.class);
        assertThat(reviewsPublished(creatorId, "APPROVED")).isEqualTo(1);
    }

    @Test // TC-F20.1.2
    void rejectingNeedsAReasonAndTheCreatorSeesIt() {
        long creatorId = newCreator();
        long adminId = newAdmin();

        assertThatThrownBy(() -> reviews.reject(adminId, creatorId, " "))
                .isInstanceOf(ValidationFailedException.class);
        assertThat(creators.findById(creatorId).orElseThrow().getVerificationStatus())
                .isEqualTo(VerificationStatus.PENDING_APPROVAL);

        asAdmin(adminId, () -> reviews.reject(adminId, creatorId, "  Account is private.  "));
        assertThat(reviewsPublished(creatorId, "REJECTED")).isEqualTo(1);

        var status = statuses.statusOf(creatorId);
        assertThat(status.verificationStatus()).isEqualTo(VerificationStatus.REJECTED);
        assertThat(status.rejectionReason()).isEqualTo("Account is private.");
        assertThat(creators.findById(creatorId).orElseThrow().getStorefrontSlug()).isNull();
        assertAudit("CREATOR_REJECTED", creatorId, adminId);
    }

    @Test // TC-F20.1.3
    void approvalIsBlockedWhileTheSocialAccountNeedsReconnection() {
        long creatorId = newCreator();
        long adminId = newAdmin();
        jdbc.update("UPDATE social_account SET status = 'NEEDS_RECONNECTION' WHERE creator_id = ?", creatorId);

        assertThat(reviews.get(creatorId).needsReconnection()).isTrue();
        assertThatThrownBy(() -> reviews.approve(adminId, creatorId))
                .isInstanceOf(ReviewNotAllowedException.class)
                .hasMessageContaining("Needs reconnection");

        assertThat(creators.findById(creatorId).orElseThrow().getVerificationStatus())
                .isEqualTo(VerificationStatus.PENDING_APPROVAL);
    }

    @Test // TC-F20.1.4
    void anUnreviewedCreatorStaysPending() {
        long creatorId = newCreator();

        assertThat(statuses.statusOf(creatorId).verificationStatus()).isEqualTo(VerificationStatus.PENDING_APPROVAL);
        assertThat(creators.findById(creatorId).orElseThrow().getStorefrontSlug()).isNull();
    }

    @Test
    void aProfileCanBeReviewedOnlyOnce() {
        long creatorId = newCreator();
        long adminId = newAdmin();
        reviews.approve(adminId, creatorId);

        assertThatThrownBy(() -> reviews.reject(adminId, creatorId, "Changed my mind"))
                .isInstanceOf(ReviewNotAllowedException.class);
    }

    @Test
    void unknownCreatorIsNotFound() {
        assertThatThrownBy(() -> reviews.get(-1)).isInstanceOf(CreatorNotFoundException.class);
    }

    @Test
    void concurrentRejectionWaitsForApprovalAndCannotOverwriteIt() throws Exception {
        long creatorId = newCreator();
        long approver = newAdmin();
        long rejecter = newAdmin();
        CountDownLatch approvalWritten = new CountDownLatch(1);
        CountDownLatch allowCommit = new CountDownLatch(1);
        CountDownLatch rejectionStarted = new CountDownLatch(1);

        try (var workers = Executors.newFixedThreadPool(2)) {
            var approval = workers.submit(() -> transaction.executeWithoutResult(status -> {
                asAdmin(approver, () -> reviews.approve(approver, creatorId));
                approvalWritten.countDown();
                await(allowCommit);
            }));
            try {
                await(approvalWritten);
                var rejection = workers.submit(() -> {
                    rejectionStarted.countDown();
                    reviews.reject(rejecter, creatorId, "Changed my mind");
                });
                await(rejectionStarted);
                assertThatThrownBy(() -> rejection.get(250, TimeUnit.MILLISECONDS))
                        .isInstanceOf(TimeoutException.class);
                allowCommit.countDown();
                approval.get(5, TimeUnit.SECONDS);
                assertThatThrownBy(() -> rejection.get(5, TimeUnit.SECONDS))
                        .hasCauseInstanceOf(ReviewNotAllowedException.class);
            } finally {
                allowCommit.countDown();
            }
        }

        assertThat(creators.findById(creatorId).orElseThrow().getReviewedBy()).isEqualTo(approver);
        assertAudit("CREATOR_APPROVED", creatorId, approver);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_log WHERE entity_id = ? AND action = ?",
                Integer.class, creatorId, "CREATOR_REJECTED")).isZero();
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Interrupted waiting for review transaction", e);
        }
    }

    private void assertAudit(String action, long creatorId, long adminId) {
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM audit_log
                WHERE action = ? AND entity_id = ? AND entity_type = 'app_user' AND actor_user_id = ?
                    AND actor_label = 'reviewer@example.com' AND details ->> 'adminId' = ?
                """, Integer.class, action, creatorId, adminId, Long.toString(adminId))).isOne();
    }

    private static <T> T asAdmin(long adminId, Supplier<T> review) {
        Jwt jwt = Jwt.withTokenValue("test-admin").header("alg", "RS256").subject(Long.toString(adminId))
                .claim("role", "ADMIN").claim("mfa", true).claim("email", "reviewer@example.com").build();
        var context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(PlatformJwt.converter().convert(jwt));
        SecurityContextHolder.setContext(context);
        try {
            return review.get();
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    @Test
    void rolledBackReviewDoesNotPublishAnEvent() {
        long creatorId = newCreator();
        long adminId = newAdmin();
        transaction.executeWithoutResult(status -> {
            asAdmin(adminId, () -> reviews.approve(adminId, creatorId));
            assertThat(reviewsPublished(creatorId, "APPROVED")).isEqualTo(1);
            status.setRollbackOnly();
        });
        assertThat(reviewsPublished(creatorId, "APPROVED")).isZero();
        assertThat(creators.findById(creatorId).orElseThrow().getVerificationStatus())
                .isEqualTo(VerificationStatus.PENDING_APPROVAL);
    }

    private long reviewsPublished(long creatorId, String decision) {
        return jdbc.queryForObject("""
                SELECT count(*) FROM outbox WHERE type = 'creator.profile-reviewed'
                    AND aggregate_id = ? AND payload->>'decision' = ?
                """, Long.class, Long.toString(creatorId), decision);
    }

    private long newCreator() {
        return registration.register(new CreatorRegistrationRequest("Lara", UUID.randomUUID() + "@example.com",
                "correct horse", "Street food", "Beirut", 10_000L, 30_000L, null,
                List.of(new SocialAccountRegistrationRequest("instagram", "lara." + UUID.randomUUID())))).id();
    }

    private long newAdmin() {
        return CreatorFixtures.newUser(jdbc, "ADMIN");
    }
}
