package com.flavors;

import com.flavors.payment.config.PaymentConfig;
import com.flavors.payment.config.PayoutConfig;
import com.flavors.payment.controller.BrandEscrowController;
import com.flavors.payment.controller.CreatorEscrowController;
import com.flavors.payment.mapper.EscrowMapper;
import com.flavors.payment.provider.DemoPaymentProvider;
import com.flavors.payment.provider.SimulatedPaymentProvider;
import com.flavors.payment.provider.UnavailablePaymentProvider;
import com.flavors.payment.provider.WhishPaymentProvider;
import com.flavors.payment.service.impl.PaymentServiceImpl;
import com.flavors.payment.staging.RestCampaignFacade;
import com.flavors.service.impl.AuditLoggerImpl;
import com.flavors.service.impl.IdempotencyServiceImpl;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Import;

/** The pre-cutover payment service serves escrow reads on its private service address. */
@SpringBootApplication(scanBasePackageClasses = RestCampaignFacade.class)
@Import({
        BrandEscrowController.class, CreatorEscrowController.class, EscrowMapper.class,
        PaymentServiceImpl.class, PaymentConfig.class, PayoutConfig.class,
        DemoPaymentProvider.class, SimulatedPaymentProvider.class, UnavailablePaymentProvider.class,
        WhishPaymentProvider.class, AuditLoggerImpl.class, IdempotencyServiceImpl.class
})
public class PaymentApplication {

    public static void main(String[] args) {
        SpringApplication.run(PaymentApplication.class, args);
    }
}
