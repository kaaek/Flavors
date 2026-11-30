package com.flavors.payment.controller;

import com.flavors.dto.CurrentUser;
import com.flavors.payment.dto.CreatorPaymentResponse;
import com.flavors.payment.dto.CreatorPaymentsPage;
import com.flavors.payment.service.CreatorPaymentReadService;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/creator/payments")
public class CreatorPaymentController {
    private final CreatorPaymentReadService payments;

    public CreatorPaymentController(CreatorPaymentReadService payments) {
        this.payments = payments;
    }

    @GetMapping
    CreatorPaymentsPage list(@AuthenticationPrincipal CurrentUser user, @RequestParam(defaultValue = "0") int page,
                             @RequestParam(defaultValue = "20") int size) {
        return payments.list(user.getId(), page, size);
    }

    @GetMapping("/{campaignId}")
    CreatorPaymentResponse get(@AuthenticationPrincipal CurrentUser user, @PathVariable long campaignId) {
        return payments.get(user.getId(), campaignId);
    }
}
