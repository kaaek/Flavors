package com.flavors.payment.controller;

import com.flavors.dto.CurrentUser;
import com.flavors.payment.config.ConditionalOnPaymentExecution;
import com.flavors.payment.dto.EscrowResponse;
import com.flavors.payment.service.PaymentService;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** The escrow status of a campaign the creator received (FR-F7.7). Under /api/creator, so only the CREATOR role gets in. */
@RestController
@ConditionalOnPaymentExecution
@RequestMapping("/api/creator/campaigns/{campaignId}")
public class CreatorEscrowController {

    private final PaymentService payments;

    public CreatorEscrowController(PaymentService payments) {
        this.payments = payments;
    }

    @GetMapping("/escrow")
    EscrowResponse escrow(@AuthenticationPrincipal CurrentUser user, @PathVariable long campaignId) {
        return payments.getEscrowForCreator(user.getId(), campaignId);
    }
}
