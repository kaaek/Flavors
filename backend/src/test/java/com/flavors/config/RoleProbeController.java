package com.flavors.config;

import com.flavors.dto.CurrentUser;
import java.util.Map;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Test-only endpoints, one in each URL area of SecurityConfig, so RoleGuardTest can check the
 * rules before any real feature endpoint exists.
 */
@RestController
class RoleProbeController {

    @GetMapping({"/api/public/probe", "/api/creator/probe", "/api/brand/probe", "/api/admin/probe", "/api/any/probe"})
    String get() {
        return "ok";
    }

    /** What the controllers receive as {@code @AuthenticationPrincipal}: the user rebuilt from the token's claims. */
    @GetMapping("/api/any/whoami")
    Map<String, Object> whoami(@AuthenticationPrincipal CurrentUser user) {
        return Map.of("id", user.getId(), "email", user.getUsername(), "role", user.getRole().name());
    }

    @PostMapping("/api/creator/probe")
    String post() {
        return "ok";
    }
}
