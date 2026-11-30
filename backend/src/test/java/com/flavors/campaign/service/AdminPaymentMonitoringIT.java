package com.flavors.campaign.service;

import static com.flavors.campaign.service.AdminPaymentMonitoringService.Status.AWAITING_PAYMENT;
import static com.flavors.campaign.service.AdminPaymentMonitoringService.Status.CHARGE_FAILED;
import static com.flavors.campaign.service.AdminPaymentMonitoringService.Status.CHARGE_PENDING;
import static com.flavors.campaign.service.AdminPaymentMonitoringService.Status.CHARGE_RECEIVED;
import static com.flavors.campaign.service.AdminPaymentMonitoringService.Status.REFUNDED;
import static com.flavors.campaign.service.AdminPaymentMonitoringService.Status.REFUND_PENDING;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.flavors.TestcontainersConfiguration;
import com.flavors.campaign.entity.Campaign.MoneyOutcome;
import com.flavors.campaign.service.AdminPaymentMonitoringService.PaymentRow;
import com.flavors.payment.api.PaymentMonitoring.TransactionView;
import java.util.Comparator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@ActiveProfiles("test")
@Import(TestcontainersConfiguration.class)
@SpringBootTest
@Transactional
class AdminPaymentMonitoringIT {
    @Autowired AdminPaymentMonitoringService monitoring;
    @Autowired JdbcTemplate jdbc;

    private long brand;
    private long creator;

    @BeforeEach
    void participants() {
        brand = jdbc.queryForObject("""
                insert into app_user (email, password_hash, role) values ('monitoring-brand@example.test', 'x', 'BRAND')
                returning id
                """, Long.class);
        creator = jdbc.queryForObject("""
                insert into app_user (email, password_hash, role)
                values ('monitoring-creator@example.test', 'x', 'CREATOR') returning id
                """, Long.class);
        jdbc.update("insert into brand (user_id, business_name, contact_person, phone) values (?, 'Burger Co', 'K', '1')",
                brand);
        jdbc.update("""
                insert into creator_profile (user_id, display_name, food_category, location, price_min_cents,
                    price_max_cents) values (?, 'Lara', 'Burgers', 'Beirut', 0, 0)
                """, creator);
    }

    @Test
    void stablePagesAndFiltersUseTheCompleteDatasetAcrossBatchBoundaries() {
        long olderFailure = campaign("AWAITING_PAYMENT");
        long olderEscrow = escrow(olderFailure);
        charge(olderEscrow, "FAILED");
        charge(olderEscrow, "FAILED");

        jdbc.update("""
                insert into campaign (brand_id, creator_id, name, status, price_offered_cents, agreed_price_cents,
                    start_date, last_posting_date)
                select ?, ?, 'Awaiting ' || n, 'AWAITING_PAYMENT', 20000, 20000, current_date, current_date + 5
                from generate_series(1, 101) n
                """, brand, creator);

        long expired = campaign("EXPIRED");
        long newerFailure = campaign("AWAITING_PAYMENT");
        long newerEscrow = escrow(newerFailure);
        charge(newerEscrow, "FAILED");

        var first = monitoring.list(0, 5_000, null);
        var second = monitoring.list(1, 5_000, null);
        assertThat(first.size()).isEqualTo(100);
        assertThat(first.totalElements()).isEqualTo(103);
        assertThat(first.totalPages()).isEqualTo(2);
        assertThat(first.content()).hasSize(100).extracting(PaymentRow::campaignId)
                .isSortedAccordingTo(Comparator.reverseOrder()).doesNotHaveDuplicates();
        assertThat(second.content()).hasSize(3).extracting(PaymentRow::campaignId)
                .doesNotContainAnyElementsOf(first.content().stream().map(PaymentRow::campaignId).toList())
                .endsWith(olderFailure);
        assertThat(monitoring.list(2, 100, null).content()).isEmpty();
        assertThat(monitoring.list(0, 100, AWAITING_PAYMENT).totalElements()).isEqualTo(103);

        var firstFailure = monitoring.list(0, 1, CHARGE_FAILED);
        assertThat(firstFailure.totalElements()).isEqualTo(2);
        assertThat(firstFailure.totalPages()).isEqualTo(2);
        assertThat(firstFailure.content()).extracting(PaymentRow::campaignId).containsExactly(newerFailure);
        assertThat(monitoring.list(1, 1, CHARGE_FAILED).content()).extracting(PaymentRow::campaignId)
                .containsExactly(olderFailure);
        assertThatThrownBy(() -> monitoring.get(expired, 0, 20)).isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("404");

        var history = monitoring.get(olderFailure, 0, 1);
        assertThat(history.payment().brandName()).isEqualTo("Burger Co");
        assertThat(history.payment().creatorName()).isEqualTo("Lara");
        assertThat(history.history().totalElements()).isEqualTo(2);
        var lastAttempt = history.history().content().getFirst();
        assertThat(lastAttempt.status()).isEqualTo("FAILED");
        assertThat(monitoring.get(olderFailure, 1, 1).history().content()).extracting(TransactionView::id)
                .singleElement().satisfies(id -> assertThat(id).isLessThan(lastAttempt.id()));
        assertThat(monitoring.get(olderFailure, 2, 1).history().content()).isEmpty();
    }

    @Test
    void pendingEscrowOutsidePaymentWindowShowsAnIncompleteAttemptAndItsActualAmount() {
        long expired = campaign("EXPIRED");
        long escrow = escrow(expired);
        charge(escrow, "PENDING");

        var payment = monitoring.get(expired, 0, 20).payment();
        assertThat(payment.paymentStatus()).isEqualTo(CHARGE_PENDING);
        assertThat(payment.escrow().amountCents()).isEqualTo(21_500);
        assertThat(payment.expectedAmountCents()).isEqualTo(20_000);
        assertThat(monitoring.list(0, 20, AWAITING_PAYMENT).content()).isEmpty();
    }

    @Test
    void aReceivedChargeIsNotAwaitingPaymentEvenIfTheCampaignStatusHasNotChanged() {
        long campaign = campaign("AWAITING_PAYMENT");
        long escrow = escrow(campaign);
        charge(escrow, "SUCCEEDED");
        charge(escrow, "FAILED");

        var row = monitoring.get(campaign, 0, 20).payment();
        assertThat(row.awaitingPayment()).isFalse();
        assertThat(row.paymentStatus()).isEqualTo(CHARGE_RECEIVED);
        assertThat(row.escrow().latestChargeStatus()).isEqualTo("FAILED");
        assertThat(monitoring.list(0, 20, AWAITING_PAYMENT).content()).isEmpty();
    }

    @Test
    void cancellationRefundRemainsPendingUntilTheRefundOperationConfirms() {
        long campaign = campaign("CANCELLED");
        long escrow = escrow(campaign);
        long firstCharge = charge(escrow, "SUCCEEDED");
        long secondCharge = charge(escrow, "SUCCEEDED");
        jdbc.update("update escrow_payment set status = 'HELD', held_at = now() where id = ?", escrow);
        jdbc.update("""
                insert into cancellation (campaign_id, cancelled_by, stage, outcome)
                values (?, ?, 'BEFORE_WORK', 'FULL_REFUND')
                """, campaign, brand);
        long refund = authorizeRefund(escrow, firstCharge, "CANCELLED_BEFORE_WORK");
        // A distinct collected charge is returned separately. Both refund records must remain visible.
        authorizeRefund(escrow, secondCharge, "NOT_HELD_RETURN");

        var pending = monitoring.get(campaign, 0, 20).payment();
        assertThat(pending.paymentStatus()).isEqualTo(REFUND_PENDING);
        assertThat(pending.moneyOutcome()).isNull();
        assertThat(pending.escrow().refunds().authorizedCount()).isEqualTo(2);
        assertThat(pending.escrow().refundedCents()).isZero();

        long transaction = jdbc.queryForObject("""
                insert into payment_transaction (escrow_id, type, status, amount_cents)
                values (?, 'REFUND', 'SUCCEEDED', 21500) returning id
                """, Long.class, escrow);
        jdbc.update("""
                update escrow_refund_operation set status = 'CONFIRMED', confirmed_at = now(),
                    provider_ref = 'test-refund', payment_transaction_id = ?, updated_at = now() where id = ?
                """, transaction, refund);
        jdbc.update("update escrow_payment set status = 'REFUNDED', refunded_cents = amount_cents where id = ?", escrow);
        jdbc.update("update campaign set money_outcome = 'REFUNDED' where id = ?", campaign);

        var completed = monitoring.get(campaign, 0, 20).payment();
        assertThat(completed.paymentStatus()).isEqualTo(REFUNDED);
        assertThat(completed.moneyOutcome()).isEqualTo(MoneyOutcome.REFUNDED);
        assertThat(completed.escrow().refunds().confirmedCount()).isEqualTo(1);
        assertThat(completed.escrow().refunds().authorizedCount()).isEqualTo(1);
        assertThat(completed.escrow().refundedCents()).isEqualTo(21_500);
        assertThat(completed.refundPending()).isTrue();
    }

    @Test
    void aSecondEscrowForTheSameCampaignIsRejectedByTheDatabase() {
        long campaign = campaign("AWAITING_PAYMENT");
        escrow(campaign);
        assertThatThrownBy(() -> escrow(campaign)).isInstanceOf(DuplicateKeyException.class)
                .hasMessageContaining("escrow_payment_campaign_id_key");
    }

    @Test
    void pageAndSizeMustBeValid() {
        assertThatThrownBy(() -> monitoring.list(-1, 20, null)).isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("400");
        assertThatThrownBy(() -> monitoring.list(0, 0, null)).isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("400");
    }

    private long campaign(String status) {
        return jdbc.queryForObject("""
                insert into campaign (brand_id, creator_id, name, status, price_offered_cents, agreed_price_cents,
                    start_date, last_posting_date)
                values (?, ?, 'Monitoring campaign', ?, 20000, 20000, current_date, current_date + 5) returning id
                """, Long.class, brand, creator, status);
    }

    private long escrow(long campaign) {
        return jdbc.queryForObject("""
                insert into escrow_payment (campaign_id, creator_id, amount_cents, provider)
                values (?, ?, 21500, 'DEMO') returning id
                """, Long.class, campaign, creator);
    }

    private long charge(long escrow, String status) {
        return jdbc.queryForObject("""
                insert into payment_transaction (escrow_id, type, status, amount_cents)
                values (?, 'CHARGE', ?, 21500) returning id
                """, Long.class, escrow, status);
    }

    private long authorizeRefund(long escrow, long charge, String reason) {
        return jdbc.queryForObject("""
                insert into escrow_refund_operation (escrow_id, charge_transaction_id, reason, amount_cents,
                    operation_key, authorized_at, updated_at) values (?, ?, ?, 21500, ?, now(), now()) returning id
                """, Long.class, escrow, charge, reason, "test-refund-" + charge);
    }
}
