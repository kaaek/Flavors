package com.flavors.controller;

import com.flavors.dto.AdminUserPage;
import com.flavors.dto.AdminUserResponse;
import com.flavors.dto.AdminUserSearch;
import com.flavors.dto.SuspendUserRequest;
import com.flavors.platform.security.CurrentUser;
import com.flavors.service.impl.AdminUserService;
import jakarta.validation.Valid;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/admin/users")
public class AdminUserController {

    private final AdminUserService users;

    public AdminUserController(AdminUserService users) {
        this.users = users;
    }

    @GetMapping
    AdminUserPage list(@Valid AdminUserSearch search) {
        return users.list(search);
    }

    @PostMapping("/{userId}/suspend")
    AdminUserResponse suspend(@AuthenticationPrincipal CurrentUser admin, @PathVariable long userId,
                              @Valid @RequestBody SuspendUserRequest request) {
        return users.suspend(admin.id(), userId, request.reason());
    }
}
