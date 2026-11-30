package com.flavors;

import com.flavors.payment.config.PaymentConfig;
import com.flavors.payment.config.PayoutConfig;
import com.flavors.payment.controller.AdminPayoutController;
import com.flavors.payment.controller.BrandEscrowController;
import com.flavors.payment.controller.BrandPaymentController;
import com.flavors.payment.controller.CreatorEscrowController;
import com.flavors.payment.controller.DemoCheckoutController;
import com.flavors.payment.controller.PaymentCallbackController;
import com.flavors.payment.mapper.EscrowMapper;
import com.flavors.payment.messaging.PaymentMessaging;
import com.flavors.payment.provider.DemoPaymentProvider;
import com.flavors.payment.provider.SimulatedPaymentProvider;
import com.flavors.payment.provider.UnavailablePaymentProvider;
import com.flavors.payment.provider.WhishPaymentProvider;
import com.flavors.payment.service.impl.EscrowCommandServiceImpl;
import com.flavors.payment.service.impl.EscrowPayoutJob;
import com.flavors.payment.service.impl.EscrowPayoutServiceImpl;
import com.flavors.payment.service.impl.EscrowRefundJob;
import com.flavors.payment.service.impl.EscrowRefundServiceImpl;
import com.flavors.payment.service.impl.EscrowSettlementServiceImpl;
import com.flavors.payment.service.impl.PaymentReconciliationJob;
import com.flavors.payment.service.impl.PaymentServiceImpl;
import com.flavors.payment.staging.RestCampaignFacade;
import com.flavors.service.impl.AuditLoggerImpl;
import com.flavors.service.impl.IdempotencyServiceImpl;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Import;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * The payment service (EEC-95 P2 cutover). It owns every money action: the Pay, demo checkout, callback and return
 * routes, the payout review route, the escrow reads, the payout, refund and reconciliation jobs, the payment queue
 * consumers ({@code payment.commands}, {@code payment.events-in}) and the outbox relay for what it writes. The monolith
 * runs with {@code flavors.payment.execution.enabled=false} and registers none of them
 * (docs/Microservices-Payment.md, docs/EEC-95-payment-cutover-runbook.md).
 *
 * <p>The beans are listed, not scanned, so a payment class never becomes a bean of this service by accident; the
 * wiring tests ({@code PaymentCutoverWiringIT}, {@code ContractWiringIT}) fail if a consumer or a job is missing.
 */
@SpringBootApplication(scanBasePackageClasses = RestCampaignFacade.class)
@EnableScheduling
@Import({
        BrandPaymentController.class, PaymentCallbackController.class, DemoCheckoutController.class,
        AdminPayoutController.class, BrandEscrowController.class, CreatorEscrowController.class, EscrowMapper.class,
        PaymentServiceImpl.class, EscrowPayoutServiceImpl.class, EscrowRefundServiceImpl.class,
        EscrowSettlementServiceImpl.class, EscrowCommandServiceImpl.class,
        EscrowPayoutJob.class, EscrowRefundJob.class, PaymentReconciliationJob.class, PaymentMessaging.class,
        PaymentConfig.class, PayoutConfig.class,
        DemoPaymentProvider.class, SimulatedPaymentProvider.class, UnavailablePaymentProvider.class,
        WhishPaymentProvider.class, AuditLoggerImpl.class, IdempotencyServiceImpl.class
})
public class PaymentApplication {

    public static void main(String[] args) {
        SpringApplication.run(PaymentApplication.class, args);
    }
}
