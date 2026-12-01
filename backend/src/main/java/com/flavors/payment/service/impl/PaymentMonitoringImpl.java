package com.flavors.payment.service.impl;

import com.flavors.payment.api.EscrowStatus;
import com.flavors.payment.api.PaymentMonitoring;
import com.flavors.payment.api.PayoutStatus;
import com.flavors.payment.entity.EscrowRefundOperation;
import com.flavors.payment.repository.EscrowPaymentRepository;
import com.flavors.payment.repository.PaymentTransactionRepository;
import com.flavors.service.StuckOperationAlert;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@Transactional(readOnly = true)
public class PaymentMonitoringImpl implements PaymentMonitoring {

    // One row per escrow. A refund can exist for each charge, so aggregate refunds independently of the other joins.
    private static final String SNAPSHOTS = """
            select e.campaign_id, e.id, e.status, e.amount_cents,
                   charge.status as latest_charge_status,
                   (e.held_at is not null or exists (select 1 from payment_transaction t
                       where t.escrow_id = e.id and t.type = 'CHARGE' and t.status = 'SUCCEEDED')) as charge_succeeded,
                   p.status as payout_status, p.retryable, p.needs_review_at,
                   case when p.status = 'AUTHORIZED' or (p.status = 'FAILED' and p.retryable)
                       then p.authorization_check_failures end as payout_check_failures,
                   p.creator_net_cents as payout_amount,
                   case when p.status = 'CONFIRMED' then p.creator_net_cents else e.creator_net_cents end as paid_out,
                   r.authorized_count, r.confirmed_count, r.authorized_cents, r.confirmed_cents, r.retry_pending,
                   greatest(e.refunded_cents, r.confirmed_cents, ledger.refunded_cents) as refunded_cents,
                   s.creator_share_percent, s.creator_net_cents as settlement_net,
                   s.refunded_cents as settlement_refund, s.decided_at, s.settled_at,
                   pending_refund.attempts as pending_attempts, pending_refund.last_error_code as pending_error,
                   pending_refund.authorized_at as pending_authorized_at
            from escrow_payment e
            left join escrow_release_operation p on p.escrow_id = e.id
            left join escrow_dispute_settlement s on s.escrow_id = e.id
            left join lateral (
                select t.status from payment_transaction t where t.escrow_id = e.id and t.type = 'CHARGE'
                order by t.id desc limit 1
            ) charge on true
            cross join lateral (
                select count(*) filter (where status = 'AUTHORIZED') as authorized_count,
                       count(*) filter (where status = 'CONFIRMED') as confirmed_count,
                       coalesce(sum(amount_cents) filter (where status = 'AUTHORIZED'), 0) as authorized_cents,
                       coalesce(sum(amount_cents) filter (where status = 'CONFIRMED'), 0) as confirmed_cents,
                       coalesce(bool_or(last_error_code is not null) filter (where status = 'AUTHORIZED'), false)
                           as retry_pending
                from escrow_refund_operation where escrow_id = e.id
            ) r
            cross join lateral (
                select coalesce(sum(t.amount_cents), 0) as refunded_cents
                from payment_transaction t
                where t.escrow_id = e.id and t.type = 'REFUND' and t.status = 'SUCCEEDED'
            ) ledger
            left join lateral (
                select o.attempts, o.last_error_code, o.authorized_at
                from escrow_refund_operation o
                where o.escrow_id = e.id and o.status = 'AUTHORIZED'
                order by (o.attempts >= :stuckAttempts or o.last_error_code is not distinct from :unsupported) desc,
                         o.attempts desc, o.id
                limit 1
            ) pending_refund on true
            where e.campaign_id in (:ids)
            """;

    private final EscrowPaymentRepository escrows;
    private final PaymentTransactionRepository transactions;
    private final JdbcClient jdbc;

    public PaymentMonitoringImpl(EscrowPaymentRepository escrows, PaymentTransactionRepository transactions,
                                 JdbcClient jdbc) {
        this.escrows = escrows;
        this.transactions = transactions;
        this.jdbc = jdbc;
    }

    @Override
    public List<Long> campaignIdsBefore(Long beforeId, int limit) {
        return escrows.findMonitoringCampaignIds(beforeId, PageRequest.ofSize(limit));
    }

    @Override
    public long escrowCount() {
        return escrows.count();
    }

    @Override
    public long escrowCountForCampaigns(List<Long> campaignIds) {
        return escrows.countByCampaignIdIn(campaignIds);
    }

    @Override
    public Map<Long, PaymentSnapshot> snapshots(List<Long> campaignIds) {
        if (campaignIds.isEmpty()) {
            return Map.of();
        }
        return jdbc.sql(SNAPSHOTS).param("ids", campaignIds)
                .param("stuckAttempts", StuckOperationAlert.ATTEMPT_THRESHOLD)
                .param("unsupported", EscrowRefundOperation.PROVIDER_UNSUPPORTED)
                .query((rs, row) -> Map.entry(rs.getLong("campaign_id"), snapshot(rs)))
                .stream()
                .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue, PaymentMonitoringImpl::merge));
    }

    /** V5 makes campaign_id unique. Only identical projections can represent the same escrow. */
    private static PaymentSnapshot merge(PaymentSnapshot first, PaymentSnapshot second) {
        if (!first.equals(second)) {
            throw new IllegalStateException("Conflicting payment snapshots for one campaign");
        }
        return first;
    }

    @Override
    public Page<TransactionView> history(long escrowId, Pageable page) {
        return transactions.findByEscrowIdOrderByIdDesc(escrowId, page)
                .map(transaction -> new TransactionView(transaction.getId(), transaction.getType().name(),
                        transaction.getStatus().name(), transaction.getAmountCents(), transaction.getCreatedAt()));
    }

    private static PaymentSnapshot snapshot(ResultSet rs) throws SQLException {
        String payoutStatus = rs.getString("payout_status");
        Instant decidedAt = instant(rs, "decided_at");
        var settlement = decidedAt == null ? null : new Settlement(rs.getInt("creator_share_percent"),
                rs.getLong("settlement_net"), rs.getLong("settlement_refund"), decidedAt, instant(rs, "settled_at"));
        Integer attempts = rs.getObject("pending_attempts", Integer.class);
        String lastError = rs.getString("pending_error");
        boolean needsAttention = attempts != null && StuckOperationAlert.isStuck(attempts,
                EscrowRefundOperation.PROVIDER_UNSUPPORTED.equals(lastError));
        var refunds = new RefundOperations(rs.getLong("authorized_count"), rs.getLong("confirmed_count"),
                rs.getLong("authorized_cents"), rs.getLong("confirmed_cents"), rs.getBoolean("retry_pending"),
                needsAttention, attempts, lastError, instant(rs, "pending_authorized_at"));
        return new PaymentSnapshot(rs.getLong("id"), EscrowStatus.valueOf(rs.getString("status")),
                rs.getLong("amount_cents"), rs.getString("latest_charge_status"), rs.getBoolean("charge_succeeded"),
                payoutStatus == null ? null : PayoutStatus.valueOf(payoutStatus), rs.getBoolean("retryable"),
                needsReview(rs), rs.getObject("payout_amount", Long.class),
                rs.getLong("paid_out"), refunds, rs.getLong("refunded_cents"), settlement);
    }

    /** Parked for manual review, or stuck at the pre-dispatch check (StuckOperationAlert, EEC-110 T15). */
    private static boolean needsReview(ResultSet rs) throws SQLException {
        Integer checkFailures = rs.getObject("payout_check_failures", Integer.class);
        return rs.getTimestamp("needs_review_at") != null
                || (checkFailures != null && StuckOperationAlert.isStuck(checkFailures, false));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp timestamp = rs.getTimestamp(column);
        return timestamp == null ? null : timestamp.toInstant();
    }
}
