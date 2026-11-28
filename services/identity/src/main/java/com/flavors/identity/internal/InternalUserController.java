package com.flavors.identity.internal;

import com.flavors.contracts.internal.v1.InternalUsersV1;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/**
 * What the registration flows (brand, creator) call instead of writing {@code app_user} themselves, so
 * identity stays the only writer of accounts. See {@link InternalUsersV1}; not routed by the gateway.
 */
@RestController
class InternalUserController {

    private final InternalUsers users;

    InternalUserController(InternalUsers users) {
        this.users = users;
    }

    @PostMapping("/internal/users")
    ResponseEntity<InternalUsersV1.User> create(@RequestBody InternalUsersV1.CreateRequest request,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey) {
        return ResponseEntity.status(HttpStatus.CREATED).body(users.createPending(request, idempotencyKey));
    }

    @PostMapping("/internal/users/{id}/activate")
    InternalUsersV1.User activate(@PathVariable long id) {
        return users.activate(id);
    }

    @DeleteMapping("/internal/users/{id}/pending")
    ResponseEntity<Void> deletePending(@PathVariable long id) {
        users.deletePending(id);
        return ResponseEntity.noContent().build();
    }
}
