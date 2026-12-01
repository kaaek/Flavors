package com.flavors.payment.service;

import com.flavors.campaign.api.CreatorPaymentCampaign;
import com.flavors.campaign.api.CreatorPaymentCampaigns;
import com.flavors.exception.CampaignNotFoundException;
import com.flavors.exception.ValidationFailedException;
import com.flavors.payment.config.PayoutMode;
import com.flavors.payment.dto.CreatorPaymentResponse;
import com.flavors.payment.dto.CreatorPaymentsPage;
import com.flavors.payment.dto.EscrowResponse;
import com.flavors.payment.mapper.EscrowMapper;
import com.flavors.payment.repository.EscrowPaymentRepository;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.springframework.data.domain.PageRequest;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
public class CreatorPaymentReadService {
    private static final int MAX_PAGE_SIZE = 100;

    private final CreatorPaymentCampaigns campaigns;
    private final EscrowPaymentRepository escrows;
    private final EscrowMapper mapper;
    private final boolean simulatedPayouts;

    public CreatorPaymentReadService(CreatorPaymentCampaigns campaigns, EscrowPaymentRepository escrows,
                                     EscrowMapper mapper, Environment environment) {
        this.campaigns = campaigns;
        this.escrows = escrows;
        this.mapper = mapper;
        this.simulatedPayouts = PayoutMode.configured(environment) == PayoutMode.SIMULATED;
    }

    public CreatorPaymentsPage list(long creatorId, int page, int size) {
        if (size < 1 || size > MAX_PAGE_SIZE) {
            throw new ValidationFailedException("size", "Page size must be between 1 and " + MAX_PAGE_SIZE + ".");
        }
        if (page < 0 || (long) page * size > Integer.MAX_VALUE) {
            throw new ValidationFailedException("page", "Page number is out of range.");
        }
        var campaignPage = campaigns.page(creatorId, PageRequest.of(page, size));
        var paymentByCampaign = readEscrows(creatorId, campaignPage.map(CreatorPaymentCampaign::campaignId).getContent());
        var rows = campaignPage.map(campaign -> toResponse(campaign, paymentByCampaign.get(campaign.campaignId())));
        return new CreatorPaymentsPage(rows.getContent(), page, size, rows.getTotalElements(), rows.getTotalPages());
    }

    public CreatorPaymentResponse get(long creatorId, long campaignId) {
        var campaign = campaigns.get(creatorId, campaignId);
        var escrow = readEscrows(creatorId, List.of(campaignId)).get(campaignId);
        if (escrow == null && escrows.countByCampaignIdIn(List.of(campaignId)) > 0) {
            throw new CampaignNotFoundException();
        }
        return toResponse(campaign, escrow);
    }

    private Map<Long, EscrowResponse> readEscrows(long creatorId, List<Long> campaignIds) {
        if (campaignIds.isEmpty()) {
            return Map.of();
        }
        return escrows.readForCreator(creatorId, campaignIds).stream()
                .map(snapshot -> mapper.toResponse(snapshot, simulatedPayouts, simulatedPayouts))
                .collect(Collectors.toMap(EscrowResponse::campaignId, escrow -> escrow));
    }

    private CreatorPaymentResponse toResponse(CreatorPaymentCampaign campaign, EscrowResponse escrow) {
        return new CreatorPaymentResponse(campaign.campaignId(), campaign.name(), campaign.brandName(),
                campaign.campaignStatus(), campaign.agreedPriceCents(), campaign.cancellationRefundRequested(),
                campaign.disputeDecided(), escrow);
    }
}
