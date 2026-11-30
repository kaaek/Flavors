package com.flavors.payment.controller;

import com.flavors.payment.config.ConditionalOnPaymentExecution;
import com.flavors.payment.provider.DemoPaymentProvider;
import com.flavors.payment.service.PaymentService;
import java.net.URI;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.util.HtmlUtils;

@RestController
@ConditionalOnPaymentExecution
@RequestMapping(DemoPaymentProvider.CHECKOUT_PATH)
@ConditionalOnProperty(name = "flavors.whish.mode", havingValue = "demo")
public class DemoCheckoutController {

    private final DemoPaymentProvider provider;
    private final PaymentService payments;

    public DemoCheckoutController(DemoPaymentProvider provider, PaymentService payments) {
        this.provider = provider;
        this.payments = payments;
    }

    @GetMapping(produces = MediaType.TEXT_HTML_VALUE)
    ResponseEntity<String> checkout(@RequestParam String externalId, @RequestAttribute("_csrf") CsrfToken csrf) {
        if (!provider.hasCheckout(externalId)) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body("""
                <!doctype html>
                <html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width">
                <title>Flavors demo checkout</title></head>
                <body><main><h1>Flavors demo checkout</h1>
                <p>Choose a test card. No money moves.</p>
                <form method="post" action="%s">
                  <input type="hidden" name="externalId" value="%s">
                  <input type="hidden" name="%s" value="%s">
                  <button name="card" value="%s">Approve with %s</button>
                  <button name="card" value="%s">Decline with %s</button>
                </form></main></body></html>
                """.formatted(DemoPaymentProvider.CHECKOUT_PATH, HtmlUtils.htmlEscape(externalId),
                HtmlUtils.htmlEscape(csrf.getParameterName()),
                HtmlUtils.htmlEscape(csrf.getToken()), DemoPaymentProvider.APPROVED_CARD,
                DemoPaymentProvider.APPROVED_CARD, DemoPaymentProvider.DECLINED_CARD,
                DemoPaymentProvider.DECLINED_CARD));
    }

    @PostMapping(consumes = MediaType.APPLICATION_FORM_URLENCODED_VALUE)
    ResponseEntity<Void> submit(@RequestParam String externalId, @RequestParam String card) {
        if (!DemoPaymentProvider.APPROVED_CARD.equals(card) && !DemoPaymentProvider.DECLINED_CARD.equals(card)) {
            return ResponseEntity.badRequest().build();
        }
        if (!provider.submitTestCard(externalId, card)) {
            return ResponseEntity.notFound().build();
        }
        payments.reconcile(externalId);
        return ResponseEntity.status(HttpStatus.SEE_OTHER)
                .location(URI.create("/api/public/payments/return?externalId=" + externalId)).build();
    }
}
