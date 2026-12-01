
package com.flavors.payment.config;

import com.flavors.payment.provider.PayoutProvider;
import com.flavors.payment.provider.SimulatedPayoutProvider;
import com.flavors.payment.provider.UnavailablePayoutProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

@Configuration(proxyBeanMethods = false)
public class PayoutConfig {

    @Bean
    public PayoutProvider payoutProvider(Environment environment) {
        return switch (PayoutMode.configured(environment)) {
            case DISABLED -> new UnavailablePayoutProvider();
            case SIMULATED -> new SimulatedPayoutProvider();
        };
    }
}
