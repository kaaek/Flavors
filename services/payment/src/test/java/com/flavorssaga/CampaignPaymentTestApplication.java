package com.flavorssaga;

import com.flavors.FlavorsApplication;
import com.flavors.PaymentApplication;
import com.flavors.payment.staging.PaymentExceptionHandler;
import org.springframework.boot.autoconfigure.AutoConfigurationExcludeFilter;
import org.springframework.boot.autoconfigure.AutoConfigurationPackage;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.context.TypeExcludeFilter;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.FilterType;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.PropertySource;

/** Uses real campaign decisions and payment executors for tests that coordinate transactions and row locks in one JVM. */
@Configuration(proxyBeanMethods = false)
@EnableAutoConfiguration
@AutoConfigurationPackage(basePackages = "com.flavors")
@PropertySource("classpath:campaign-saga/payment-execution.properties")
@ComponentScan(basePackages = "com.flavors", excludeFilters = {
        @ComponentScan.Filter(type = FilterType.CUSTOM, classes = TypeExcludeFilter.class),
        @ComponentScan.Filter(type = FilterType.CUSTOM, classes = AutoConfigurationExcludeFilter.class),
        @ComponentScan.Filter(type = FilterType.ASSIGNABLE_TYPE, classes = {FlavorsApplication.class, PaymentApplication.class}),
        @ComponentScan.Filter(type = FilterType.REGEX,
                pattern = {"com\\.flavors\\.platform\\..*", "com\\.flavors\\.payment\\.staging\\..*"})
})
@Import(PaymentExceptionHandler.class)
public class CampaignPaymentTestApplication {
}
