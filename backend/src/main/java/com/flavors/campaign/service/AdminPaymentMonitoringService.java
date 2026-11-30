package com.flavors.campaign.service;

import com.flavors.campaign.api.CampaignStatus;
import com.flavors.campaign.entity.Campaign.MoneyOutcome;
import com.flavors.campaign.enums.CancellationOutcome;
import com.flavors.campaign.enums.DisputeStatus;
import com.flavors.campaign.repository.CampaignRepository;
import com.flavors.campaign.repository.CampaignRepository.PaymentFacts;
import com.flavors.entity.Brand;
import com.flavors.entity.CreatorProfile;
import com.flavors.payment.api.EscrowStatus;
import com.flavors.payment.api.PaymentMonitoring;
import com.flavors.payment.api.PaymentMonitoring.PaymentSnapshot;
import com.flavors.payment.api.PaymentMonitoring.TransactionView;
import com.flavors.payment.api.PayoutStatus;
import com.flavors.repository.BrandRepository;
import com.flavors.repository.CreatorProfileRepository;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
public class AdminPaymentMonitoringService {
    public static final int DEFAULT_PAGE_SIZE = 20;
    private static final int MAX_PAGE_SIZE = 100;
    private static final PageRequest BATCH = PageRequest.ofSize(MAX_PAGE_SIZE);

    private final CampaignRepository campaigns;
    private final PaymentMonitoring payments;
    private final BrandRepository brands;
    private final CreatorProfileRepository creators;

    public AdminPaymentMonitoringService(CampaignRepository campaigns, PaymentMonitoring payments,
                                         BrandRepository brands, CreatorProfileRepository creators) {
        this.campaigns = campaigns;
        this.payments = payments;
        this.brands = brands;
        this.creators = creators;
    }

    public enum Status {
        AWAITING_PAYMENT, CHARGE_PENDING, CHARGE_FAILED, CHARGE_RECEIVED, PAYMENT_INCOMPLETE,
        HELD, FROZEN, CANCELLED, DISPUTED, REFUND_PENDING, REFUNDED, PAYOUT_PENDING,
        PAYOUT_UNKNOWN, PAYOUT_FAILED, PAYOUT_CONFIRMED, RELEASED, SETTLEMENT_PENDING, SPLIT, NEEDS_REVIEW
    }

    public record PaymentRow(long campaignId, String campaignName, long brandId, String brandName,
                             Long creatorId, String creatorName, CampaignStatus campaignStatus,
                             MoneyOutcome moneyOutcome, DisputeStatus disputeStatus,
                             CancellationOutcome cancellationOutcome, Long expectedAmountCents,
                             PaymentSnapshot escrow, Status paymentStatus, boolean awaitingPayment, boolean refundPending,
                             boolean settlementPending) {}

    public record ResultPage<T>(List<T> content, int page, int size, long totalElements, long totalPages) {
        static <T> ResultPage<T> of(List<T> content, PageRequest page, long total) {
            int size = page.getPageSize();
            return new ResultPage<>(content, page.getPageNumber(), size, total, Math.ceilDiv(total, size));
        }
    }

    public record PaymentDetail(PaymentRow payment, ResultPage<TransactionView> history) {}

    public ResultPage<PaymentRow> list(int page, int size, Status status) {
        PageRequest request = pageRequest(page, size);
        return status == null ? listAll(request) : listFiltered(request, status);
    }

    private ResultPage<PaymentRow> listAll(PageRequest page) {
        // Count the union of escrow-backed campaigns and campaigns awaiting payment. Only the latter can overlap.
        long total = payments.escrowCount();
        Long before = null;
        for (var ids = campaigns.findAwaitingPaymentIds(before, BATCH); !ids.isEmpty();
                ids = campaigns.findAwaitingPaymentIds(before, BATCH)) {
            total += ids.size() - payments.escrowCountForCampaigns(ids);
            before = ids.getLast();
        }
        if (page.getOffset() >= total) {
            return ResultPage.of(List.of(), page, total);
        }

        long skip = page.getOffset();
        var selected = new ArrayList<Long>(page.getPageSize());
        before = null;
        while (selected.size() < page.getPageSize()) {
            var ids = candidateIds(before);
            if (ids.isEmpty()) {
                break;
            }
            ids.stream().skip(skip).limit(page.getPageSize() - selected.size()).forEach(selected::add);
            skip = Math.max(0, skip - ids.size());
            before = ids.getLast();
        }
        return ResultPage.of(rows(facts(selected)), page, total);
    }

    private ResultPage<PaymentRow> listFiltered(PageRequest page, Status status) {
        long total = 0;
        var selected = new ArrayList<MonitoringFacts>(page.getPageSize());
        Long before = null;
        // Filtering and counting operate on the logical union. These windows bound each domain's read.
        for (var ids = candidateIds(before); !ids.isEmpty(); ids = candidateIds(before)) {
            for (var fact : facts(ids)) {
                if (fact.matches(status)) {
                    if (total >= page.getOffset() && selected.size() < page.getPageSize()) {
                        selected.add(fact);
                    }
                    total++;
                }
            }
            before = ids.getLast();
        }
        return ResultPage.of(rows(selected), page, total);
    }

    private List<Long> candidateIds(Long before) {
        return Stream.concat(campaigns.findAwaitingPaymentIds(before, BATCH).stream(),
                        payments.campaignIdsBefore(before, BATCH.getPageSize()).stream())
                .distinct()
                .sorted(Comparator.reverseOrder())
                .limit(BATCH.getPageSize())
                .toList();
    }

    private List<MonitoringFacts> facts(List<Long> ids) {
        if (ids.isEmpty()) {
            return List.of();
        }
        var paymentsByCampaign = payments.snapshots(ids);
        return campaigns.findPaymentMonitoringFacts(ids).stream()
                .map(campaign -> new MonitoringFacts(campaign, paymentsByCampaign.get(campaign.getId())))
                .filter(MonitoringFacts::visible)
                .sorted(Comparator.comparing((MonitoringFacts fact) -> fact.campaign().getId()).reversed())
                .toList();
    }

    public PaymentDetail get(long campaignId, int page, int size) {
        PageRequest request = pageRequest(page, size);
        var facts = facts(List.of(campaignId));
        if (facts.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Campaign payment not found.");
        }
        var escrow = facts.getFirst().escrow();
        var history = ResultPage.<TransactionView>of(List.of(), request, 0);
        if (escrow != null) {
            var transactions = payments.history(escrow.escrowId(), request);
            history = ResultPage.of(transactions.getContent(), request, transactions.getTotalElements());
        }
        return new PaymentDetail(rows(facts).getFirst(), history);
    }

    private static PageRequest pageRequest(int page, int size) {
        if (page < 0 || size < 1) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Page must be non-negative and size must be positive.");
        }
        // JPA history queries use an int offset. Report impossible offsets as invalid arguments.
        int boundedSize = Math.min(size, MAX_PAGE_SIZE);
        if ((long) page * boundedSize > Integer.MAX_VALUE) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Page offset is too large.");
        }
        return PageRequest.of(page, boundedSize);
    }

    private List<PaymentRow> rows(List<MonitoringFacts> facts) {
        if (facts.isEmpty()) {
            return List.of();
        }
        var brandIds = facts.stream().map(fact -> fact.campaign().getBrandId()).distinct().toList();
        var creatorIds = facts.stream().map(fact -> fact.campaign().getCreatorId())
                .filter(Objects::nonNull).distinct().toList();
        var brandNames = brands.findAllById(brandIds).stream()
                .collect(Collectors.toMap(Brand::getUserId, Function.identity()));
        var creatorNames = creators.findAllById(creatorIds).stream()
                .collect(Collectors.toMap(CreatorProfile::getUserId, Function.identity()));

        return facts.stream().map(fact -> {
            var campaign = fact.campaign();
            var brand = brandNames.get(campaign.getBrandId());
            Long creatorId = campaign.getCreatorId();
            var creator = creatorId == null ? null : creatorNames.get(creatorId);
            String brandName = brand == null ? "Brand #" + campaign.getBrandId() : brand.getBusinessName();
            String creatorName = creatorId == null ? "Not assigned"
                    : creator == null ? "Creator #" + creatorId : creator.getDisplayName();
            return new PaymentRow(campaign.getId(), campaign.getName(), campaign.getBrandId(), brandName,
                    creatorId, creatorName, campaign.getStatus(), campaign.getMoneyOutcome(), campaign.getDisputeStatus(),
                    campaign.getCancellationOutcome(), campaign.getAgreedPriceCents(), fact.escrow(), fact.status(),
                    fact.awaitingPayment(), fact.refundPending(), fact.settlementPending());
        }).toList();
    }

    private record MonitoringFacts(PaymentFacts campaign, PaymentSnapshot escrow) {
        boolean visible() {
            return escrow != null || campaign.getStatus() == CampaignStatus.AWAITING_PAYMENT;
        }

        boolean awaitingPayment() {
            return campaign.getStatus() == CampaignStatus.AWAITING_PAYMENT
                    && (escrow == null || (escrow.escrowStatus() == EscrowStatus.PENDING && !escrow.chargeSucceeded()));
        }

        boolean refundPending() {
            return escrow != null && (escrow.refunds().authorizedCount() > 0
                    || (campaign.getCancellationOutcome() == CancellationOutcome.FULL_REFUND
                        && escrow.escrowStatus() != EscrowStatus.REFUNDED
                        && campaign.getMoneyOutcome() != MoneyOutcome.REFUNDED));
        }

        boolean settlementPending() {
            var settlement = escrow == null ? null : escrow.settlement();
            return settlement != null ? settlement.settledAt() == null
                    : campaign.getDisputeStatus() == DisputeStatus.DECIDED && campaign.getMoneyOutcome() == null;
        }

        boolean matches(Status filter) {
            return switch (filter) {
                case AWAITING_PAYMENT -> awaitingPayment();
                case CANCELLED -> campaign.getStatus() == CampaignStatus.CANCELLED;
                case DISPUTED -> campaign.getStatus() == CampaignStatus.DISPUTED;
                case NEEDS_REVIEW -> escrow != null && (escrow.needsReview() || escrow.refunds().needsAttention());
                case REFUND_PENDING -> refundPending();
                case SETTLEMENT_PENDING -> settlementPending();
                case HELD -> escrow != null && escrow.escrowStatus() == EscrowStatus.HELD;
                case FROZEN -> escrow != null && escrow.escrowStatus() == EscrowStatus.FROZEN;
                case PAYOUT_PENDING -> escrow != null && (escrow.payoutStatus() == PayoutStatus.AUTHORIZED
                        || escrow.payoutStatus() == PayoutStatus.SUBMITTED);
                case PAYOUT_UNKNOWN -> escrow != null && escrow.payoutStatus() == PayoutStatus.UNKNOWN;
                case PAYOUT_FAILED -> escrow != null && escrow.payoutStatus() == PayoutStatus.FAILED;
                case PAYOUT_CONFIRMED -> escrow != null && escrow.payoutStatus() == PayoutStatus.CONFIRMED;
                default -> status() == filter;
            };
        }

        Status status() {
            if (escrow == null) {
                return Status.AWAITING_PAYMENT;
            }
            if (settlementPending()) {
                return Status.SETTLEMENT_PENDING;
            }
            var settlement = escrow.settlement();
            MoneyOutcome outcome = campaign.getMoneyOutcome();
            if (outcome == MoneyOutcome.SPLIT
                    || (settlement != null && settlement.creatorSharePercent() > 0
                        && settlement.creatorSharePercent() < 100)) {
                return Status.SPLIT;
            }
            if (outcome == MoneyOutcome.REFUNDED) {
                return Status.REFUNDED;
            }
            if (outcome == MoneyOutcome.RELEASED) {
                return Status.RELEASED;
            }
            return switch (escrow.escrowStatus()) {
                case REFUNDED -> Status.REFUNDED;
                case RELEASED -> Status.RELEASED;
                case HELD -> operationStatus(Status.HELD);
                case FROZEN -> operationStatus(Status.FROZEN);
                case PENDING -> chargeStatus();
            };
        }

        private Status operationStatus(Status fallback) {
            if (refundPending()) {
                return Status.REFUND_PENDING;
            }
            return switch (escrow.payoutStatus()) {
                case AUTHORIZED, SUBMITTED -> Status.PAYOUT_PENDING;
                case UNKNOWN -> Status.PAYOUT_UNKNOWN;
                case FAILED -> Status.PAYOUT_FAILED;
                case CONFIRMED -> Status.PAYOUT_CONFIRMED;
                case null -> fallback;
            };
        }

        private Status chargeStatus() {
            if (refundPending()) {
                return Status.REFUND_PENDING;
            }
            if (escrow.chargeSucceeded()) {
                return Status.CHARGE_RECEIVED;
            }
            return switch (escrow.latestChargeStatus()) {
                case "PENDING" -> Status.CHARGE_PENDING;
                case "FAILED" -> Status.CHARGE_FAILED;
                case null, default -> awaitingPayment() ? Status.AWAITING_PAYMENT : Status.PAYMENT_INCOMPLETE;
            };
        }
    }
}
