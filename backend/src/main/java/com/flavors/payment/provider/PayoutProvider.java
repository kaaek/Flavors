package com.flavors.payment.provider;


/** Separate from collection. Implementations must deduplicate submits by operationKey and support reconciliation. */
public interface PayoutProvider {
    String name();
    boolean available();
    boolean simulated();
    PayoutResult submit(PayoutRequest request);
    PayoutResult query(PayoutRequest request, String providerRef);
}
