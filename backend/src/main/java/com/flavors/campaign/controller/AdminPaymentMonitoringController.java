package com.flavors.campaign.controller;

import com.flavors.campaign.service.AdminPaymentMonitoringService;
import com.flavors.campaign.service.AdminPaymentMonitoringService.PaymentRow;
import com.flavors.campaign.service.AdminPaymentMonitoringService.PaymentDetail;

import java.util.List;

import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/admin/payments")
@PreAuthorize("hasAuthority('ROLE_ADMIN_MFA')")
public class AdminPaymentMonitoringController {

    private final AdminPaymentMonitoringService monitoring;

    public AdminPaymentMonitoringController(
            AdminPaymentMonitoringService monitoring) {

        this.monitoring = monitoring;
    }

    @GetMapping
    public List<PaymentRow> list() {
        return monitoring.list();
    }

    @GetMapping("/{campaignId}")
    public PaymentDetail get(@PathVariable long campaignId) {
        return monitoring.get(campaignId);
    }
}