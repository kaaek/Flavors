package com.flavors.campaign.controller;

import static com.flavors.campaign.service.AdminPaymentMonitoringService.DEFAULT_PAGE_SIZE;

import com.flavors.campaign.service.AdminPaymentMonitoringService;
import com.flavors.campaign.service.AdminPaymentMonitoringService.PaymentRow;
import com.flavors.campaign.service.AdminPaymentMonitoringService.PaymentDetail;
import com.flavors.campaign.service.AdminPaymentMonitoringService.ResultPage;
import com.flavors.campaign.service.AdminPaymentMonitoringService.Status;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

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
    public ResultPage<PaymentRow> list(@RequestParam(defaultValue = "0") int page,
                                      @RequestParam(defaultValue = "" + DEFAULT_PAGE_SIZE) int size,
                                      @RequestParam(required = false) Status status) {
        return monitoring.list(page, size, status);
    }

    @GetMapping("/{campaignId}")
    public PaymentDetail get(@PathVariable long campaignId,
                             @RequestParam(defaultValue = "0") int page,
                             @RequestParam(defaultValue = "" + DEFAULT_PAGE_SIZE) int size) {
        return monitoring.get(campaignId, page, size);
    }
}
