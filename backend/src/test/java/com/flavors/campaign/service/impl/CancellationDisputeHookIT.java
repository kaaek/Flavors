package com.flavors.campaign.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.flavors.TestcontainersConfiguration;
import com.flavors.campaign.dto.CancelCampaignResponse;
import com.flavors.campaign.entity.Campaign;
import com.flavors.campaign.service.CampaignCancellationService;
import com.flavors.campaign.service.CampaignCancellationService.Side;
import com.flavors.campaign.service.CancellationDisputeGateway;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * The hook between cancellation and the dispute process (FR-F9.3): when a {@link CancellationDisputeGateway} opens a
 * dispute, the cancellation service records the cancellation as {@code WORK_STARTED} / {@code DISPUTE_OPENED} and answers
 * with the gateway's result; when the gateway cannot take the request it is refused with a 409 and recorded. The test
 * gateway stands in for EEC-54's real one ({@code DisputeOpener}, covered end to end by {@code DisputeSettlementIT}): it
 * says yes or no on demand and moves nothing.
 */
@Import({TestcontainersConfiguration.class, CancellationDisputeHookIT.OpensTheDispute.class})
@SpringBootTest
class CancellationDisputeHookIT {

    static final AtomicInteger OPENED = new AtomicInteger();
    static final java.util.concurrent.atomic.AtomicBoolean TAKES_IT = new java.util.concurrent.atomic.AtomicBoolean(true);

    @TestConfiguration(proxyBeanMethods = false)
    static class OpensTheDispute {

        @Bean
        @Primary
        CancellationDisputeGateway testGateway() {
            return (Campaign campaign, long cancelledBy, Instant now) -> {
                OPENED.incrementAndGet();
                return TAKES_IT.get();
            };
        }
    }

    @Autowired CampaignCancellationService cancellations;
    @Autowired JdbcTemplate jdbc;

    @Test
    void whenTheDisputeProcessCannotTakeTheRequestTheCancelIsRefusedWith409AndRecordedAndNothingMoves() {
        TAKES_IT.set(false);
        try {
            Setup f = setup();
            String key = UUID.randomUUID().toString();

            assertThatThrownBy(() -> cancellations.cancel(Side.CREATOR, f.creator(), f.campaign(), key))
                    .isInstanceOf(com.flavors.exception.CancellationRequiresDisputeException.class);
            // The same click again is answered the same, without asking the gateway again.
            assertThatThrownBy(() -> cancellations.cancel(Side.CREATOR, f.creator(), f.campaign(), key))
                    .isInstanceOf(com.flavors.exception.CancellationRequiresDisputeException.class);

            assertThat(jdbc.queryForObject("SELECT status FROM campaign WHERE id = ?", String.class, f.campaign()))
                    .isEqualTo("ACTIVE");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM cancellation WHERE campaign_id = ?", Integer.class,
                    f.campaign())).isZero();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_log WHERE action = "
                    + "'CAMPAIGN_CANCELLATION_REQUESTED_AFTER_WORK_STARTED' AND entity_id = ?", Integer.class,
                    f.campaign())).isEqualTo(1);
        } finally {
            TAKES_IT.set(true);
        }
    }

    private record Setup(long brand, long creator, long campaign) {
    }

    private Setup setup() {
        long brand = user("BRAND");
        long creator = user("CREATOR");
        jdbc.update("INSERT INTO brand (user_id, business_name, contact_person, phone) VALUES (?, 'Burger Co', 'K', '1')", brand);
        jdbc.update("INSERT INTO creator_profile (user_id, display_name, food_category, location, price_min_cents, "
                + "price_max_cents) VALUES (?, 'Lara', 'Burgers', 'Beirut', 1000, 5000)", creator);
        long campaign = jdbc.queryForObject("""
                INSERT INTO campaign (brand_id, creator_id, name, status, price_offered_cents, agreed_price_cents,
                                      start_date, last_posting_date, sent_at, accepted_at, payment_deadline)
                VALUES (?, ?, 'Hook', 'ACTIVE', 50000, 65000, current_date - 3, current_date + 10,
                        now() - interval '5 days', now() - interval '4 days', now() - interval '1 day')
                RETURNING id
                """, Long.class, brand, creator);
        return new Setup(brand, creator, campaign);
    }

    @Test
    void whenTheDisputeProcessTakesTheRequestTheCancellationIsRecordedAsDisputeOpened() {
        long brand = user("BRAND");
        long creator = user("CREATOR");
        jdbc.update("INSERT INTO brand (user_id, business_name, contact_person, phone) VALUES (?, 'Burger Co', 'K', '1')", brand);
        jdbc.update("INSERT INTO creator_profile (user_id, display_name, food_category, location, price_min_cents, "
                + "price_max_cents) VALUES (?, 'Lara', 'Burgers', 'Beirut', 1000, 5000)", creator);
        long campaign = jdbc.queryForObject("""
                INSERT INTO campaign (brand_id, creator_id, name, status, price_offered_cents, agreed_price_cents,
                                      start_date, last_posting_date, sent_at, accepted_at, payment_deadline)
                VALUES (?, ?, 'Hook', 'ACTIVE', 50000, 65000, current_date - 3, current_date + 10,
                        now() - interval '5 days', now() - interval '4 days', now() - interval '1 day')
                RETURNING id
                """, Long.class, brand, creator);

        CancelCampaignResponse response = cancellations.cancel(Side.CREATOR, creator, campaign, UUID.randomUUID().toString());

        assertThat(OPENED.get()).isEqualTo(1);
        assertThat(response.stage()).isEqualTo("WORK_STARTED");
        assertThat(response.outcome()).isEqualTo("DISPUTE_OPENED");
        assertThat(response.refundPending()).isFalse();
        assertThat(response.warningIssued()).isFalse();
        assertThat(jdbc.queryForMap("SELECT stage, outcome, cancelled_by FROM cancellation WHERE campaign_id = ?", campaign))
                .containsEntry("stage", "WORK_STARTED").containsEntry("outcome", "DISPUTE_OPENED")
                .containsEntry("cancelled_by", creator);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_log WHERE action = 'CAMPAIGN_CANCELLATION_DISPUTED' "
                + "AND entity_id = ?", Integer.class, campaign)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox WHERE payload->>'campaignId' = ? "
                + "AND type = 'payment.cmd.refund-escrow'", Integer.class, Long.toString(campaign)))
                .as("the dispute process owns the money, not the cancellation").isZero();
    }

    private long user(String role) {
        return jdbc.queryForObject("INSERT INTO app_user (email, password_hash, role) VALUES (?, '{noop}x', ?) RETURNING id",
                Long.class, UUID.randomUUID() + "@example.com", role);
    }
}
