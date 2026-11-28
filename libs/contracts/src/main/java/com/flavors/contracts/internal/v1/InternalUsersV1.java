package com.flavors.contracts.internal.v1;

/**
 * Identity's internal user API (plan section 1.3, "Registration"). It is reachable only inside the cluster
 * or compose network (the gateway does not route {@code /internal/**}) and needs the shared internal key in
 * the {@code X-Flavors-Internal-Key} header.
 *
 * <pre>
 * POST   /internal/users                 CreateRequest  -> 201 User   (status PENDING_PROFILE; 409 if the email is taken)
 * POST   /internal/users/{id}/activate                  -> 200 User   (PENDING_PROFILE becomes ACTIVE)
 * DELETE /internal/users/{id}/pending                   -> 204        (deletes the user only while still PENDING_PROFILE)
 * </pre>
 */
public final class InternalUsersV1 {

    public static final String KEY_HEADER = "X-Flavors-Internal-Key";

    private InternalUsersV1() {
    }

    /** @param role {@code CREATOR} or {@code BRAND}; an admin is never created through this API */
    public record CreateRequest(String email, String password, String role) {
    }

    /** @param status {@code PENDING_PROFILE}, {@code ACTIVE} or {@code SUSPENDED} */
    public record User(long id, String email, String role, String status) {
    }
}
