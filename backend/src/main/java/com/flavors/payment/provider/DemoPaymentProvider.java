package com.flavors.payment.provider;

import com.flavors.payment.config.ConditionalOnPaymentExecution;
import java.net.URI;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Component;

/** Local checkout with fixed test cards and immutable outcomes for each attempt. */
@Component
@ConditionalOnPaymentExecution
@ConditionalOnProperty(name = "flavors.whish.mode", havingValue = "demo")
public class DemoPaymentProvider implements PaymentProvider {

    public static final String NAME = "DEMO";
    public static final String CHECKOUT_PATH = "/api/public/payments/demo";
    public static final String APPROVED_CARD = "4242424242424242";
    public static final String DECLINED_CARD = "4000000000000002";

    private record Checkout(long amountCents, String currency, ProviderPaymentStatus status) {}

    private final ConcurrentMap<String, Checkout> checkouts = new ConcurrentHashMap<>();

    public DemoPaymentProvider(Environment environment) {
        if (environment.acceptsProfiles(Profiles.of("prod", "production"))) {
            throw new IllegalStateException("Demo payments are forbidden in production.");
        }
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public HostedPaymentSession startHostedPayment(HostedPaymentRequest request) {
        checkouts.putIfAbsent(request.reference(),
                new Checkout(request.amountCents(), request.currency(), ProviderPaymentStatus.PENDING));
        return new HostedPaymentSession(URI.create(request.redirectUrl())
                .resolve(CHECKOUT_PATH + "?externalId=" + request.reference()).toString());
    }

    public boolean hasCheckout(String reference) {
        return checkouts.containsKey(reference);
    }

    public boolean submitTestCard(String reference, String card) {
        ProviderPaymentStatus outcome = switch (card) {
            case APPROVED_CARD -> ProviderPaymentStatus.PAID;
            case DECLINED_CARD -> ProviderPaymentStatus.FAILED;
            default -> throw new IllegalArgumentException("Choose a displayed demo card.");
        };
        return checkouts.computeIfPresent(reference, (key, checkout) ->
                checkout.status() == ProviderPaymentStatus.PENDING
                        ? new Checkout(checkout.amountCents(), checkout.currency(), outcome)
                        : checkout) != null;
    }

    @Override
    public ProviderPaymentStatus queryStatus(String reference, long amountCents, String currency) {
        Checkout checkout = checkouts.get(reference);
        if (checkout == null || checkout.amountCents() != amountCents || !checkout.currency().equals(currency)) {
            return ProviderPaymentStatus.PENDING;
        }
        return checkout.status();
    }

    /** The confirmed demo refund has a stable reference. The caller persists it with the charge. */
    public String refund(String reference, long amountCents, String currency) {
        if (queryStatus(reference, amountCents, currency) != ProviderPaymentStatus.PAID) {
            throw new IllegalStateException("A demo refund requires a paid checkout for the same amount.");
        }
        return "demo-refund:" + reference;
    }

    /** Computes the same simulated receipt on replay, including after a restart. No external transfer occurs. */
    public String refundOperation(String operationKey, String reference, long chargedCents, long refundCents,
                                  String currency) {
        if (operationKey == null || operationKey.isBlank() || reference == null || reference.isBlank()
                || refundCents <= 0 || refundCents > chargedCents || !"USD".equals(currency)) {
            throw new IllegalArgumentException("Invalid demo refund details.");
        }

        if (hasCheckout(reference) && queryStatus(reference, chargedCents, currency) != ProviderPaymentStatus.PAID) {
            throw new IllegalStateException("A demo refund requires a paid checkout for the same original amount.");
        }

        return "demo-refund:" + operationKey;
    }
}
