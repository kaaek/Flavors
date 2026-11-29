package com.flavors.campaign.service;

import com.flavors.campaign.api.CampaignStatus;
import com.flavors.campaign.entity.Campaign;
import com.flavors.campaign.repository.CampaignRepository;
import com.flavors.payment.api.EscrowStatus;
import com.flavors.payment.api.PaymentMonitoring;
import com.flavors.payment.api.PaymentMonitoring.TransactionView;
import com.flavors.repository.BrandRepository;
import com.flavors.repository.CreatorProfileRepository;
import com.flavors.entity.Brand;
import com.flavors.entity.CreatorProfile;

import java.util.List;
import java.util.Map;
import java.util.Comparator;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

@Service
@Transactional(readOnly = true)
public class AdminPaymentMonitoringService {

    private final CampaignRepository campaigns;
    private final PaymentMonitoring payments;
    private final BrandRepository brands;
    private final CreatorProfileRepository creators;

    public AdminPaymentMonitoringService(
            CampaignRepository campaigns,
            PaymentMonitoring payments,
            BrandRepository brands,
            CreatorProfileRepository creators) {

        this.campaigns = campaigns;
        this.payments = payments;
        this.brands = brands;
        this.creators = creators;
    }

    public record PaymentRow(
            Long campaignId,
            String campaignName,
            Long brandId,
            String brandName,
            Long creatorId,
            String creatorName,
            EscrowStatus escrowStatus,
            String displayStatus,
            Long amountCents
    ) {}

    public record PaymentDetail(
            PaymentRow payment,
            List<TransactionView> history
    ) {}

    public List<PaymentRow> list() {

        Map<Long, EscrowStatus> statuses = payments.statuses();

        return campaigns.findAll()
                .stream()
                .filter(campaign ->
                        statuses.containsKey(campaign.getId())
                        || campaign.getStatus()
                                == CampaignStatus.AWAITING_PAYMENT)
                .sorted(Comparator.comparing(
                        Campaign::getId).reversed())
                .map(campaign -> row(
                        campaign,
                        statuses.get(campaign.getId())))
                .toList();
    }

    public PaymentDetail get(long campaignId) {

        Campaign campaign = campaigns.findById(campaignId)
                .orElseThrow(() -> new ResponseStatusException(
                        HttpStatus.NOT_FOUND,
                        "Campaign not found."));

        var details = payments.details(campaignId);

        if (details.isEmpty()
                && campaign.getStatus()
                        != CampaignStatus.AWAITING_PAYMENT) {

            throw new ResponseStatusException(
                    HttpStatus.NOT_FOUND,
                    "Campaign payment not found.");
        }

        return new PaymentDetail(
                row(campaign, details
                        .map(PaymentMonitoring.PaymentDetails::escrowStatus)
                        .orElse(null)),
                details
                        .map(PaymentMonitoring.PaymentDetails::history)
                        .orElse(List.of()));
    }

    private PaymentRow row(
            Campaign campaign,
            EscrowStatus status) {

        String brandName = brands.findById(campaign.getBrandId())
                .map(Brand::getBusinessName)
                .orElse("Brand #" + campaign.getBrandId());

        String creatorName = campaign.getCreatorId() == null
                ? "Not assigned"
                : creators.findById(campaign.getCreatorId())
                        .map(CreatorProfile::getDisplayName)
                        .orElse("Creator #" + campaign.getCreatorId());

        return new PaymentRow(
                campaign.getId(),
                campaign.getName(),
                campaign.getBrandId(),
                brandName,
                campaign.getCreatorId(),
                creatorName,
                status,
                displayStatus(status),
                campaign.getAgreedPriceCents());
    }

    private String displayStatus(EscrowStatus status) {

        if (status == null) {
            return "Awaiting payment";
        }

        return switch (status) {
            case PENDING -> "Awaiting payment";
            case HELD -> "Held";
            case RELEASED -> "Released";
            case FROZEN -> "Frozen";
            case REFUNDED -> "Refunded";
        };
    }
}