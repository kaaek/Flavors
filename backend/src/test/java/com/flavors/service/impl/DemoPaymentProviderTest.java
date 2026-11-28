package com.flavors.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.flavors.dto.HostedPaymentRequest;
import com.flavors.enums.ProviderPaymentStatus;
import com.flavors.service.PaymentProvider;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.mock.env.MockEnvironment;

class DemoPaymentProviderTest {

    private final ApplicationContextRunner context = new ApplicationContextRunner()
            .withUserConfiguration(DemoPaymentProvider.class, SimulatedPaymentProvider.class,
                    UnavailablePaymentProvider.class, WhishPaymentProvider.class);

    @Test
    void demoSelectsOnlyTheLocalProviderWithoutCredentials() {
        context.withPropertyValues("flavors.whish.mode=demo").run(application ->
                assertThat(application).hasSingleBean(PaymentProvider.class).hasSingleBean(DemoPaymentProvider.class));
    }

    @Test
    void productionUsesDisabledProviderAndRejectsDemoEvenWithDevActive() {
        context.withPropertyValues("spring.profiles.active=prod", "flavors.whish.mode=disabled").run(application ->
                assertThat(application).hasSingleBean(PaymentProvider.class)
                        .hasSingleBean(UnavailablePaymentProvider.class));
        context.withPropertyValues("spring.profiles.active=dev,prod", "flavors.whish.mode=demo").run(application ->
                assertThat(application.getStartupFailure()).hasRootCauseMessage("Demo payments are forbidden in production."));
    }

    @Test
    void onlyAnApprovedCheckoutProducesAStableFullRefundReference() {
        DemoPaymentProvider provider = new DemoPaymentProvider(new MockEnvironment());
        provider.startHostedPayment(new HostedPaymentRequest("demo:ref", 100, "USD", "invoice",
                "http://localhost/api/public/payments/callback", "http://localhost/api/public/payments/return"));

        assertThatThrownBy(() -> provider.refund("demo:ref", 100, "USD")).isInstanceOf(IllegalStateException.class);
        assertThat(provider.submitTestCard("unknown", DemoPaymentProvider.APPROVED_CARD)).isFalse();
        assertThat(provider.submitTestCard("demo:ref", DemoPaymentProvider.APPROVED_CARD)).isTrue();
        assertThat(provider.queryStatus("demo:ref", 100, "USD")).isEqualTo(ProviderPaymentStatus.PAID);
        assertThat(provider.refund("demo:ref", 100, "USD")).isEqualTo("demo-refund:demo:ref");
        assertThat(provider.refund("demo:ref", 100, "USD")).isEqualTo("demo-refund:demo:ref");
        assertThatThrownBy(() -> provider.refund("demo:ref", 99, "USD")).isInstanceOf(IllegalStateException.class);
    }
}
