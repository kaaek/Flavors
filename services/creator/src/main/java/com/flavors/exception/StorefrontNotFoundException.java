package com.flavors.exception;

/** The storefront does not exist or is not visible (unknown slug, not approved, inactive account). Maps to 404. */
public class StorefrontNotFoundException extends RuntimeException {

    public StorefrontNotFoundException() {
        super("Storefront not found");
    }
}
