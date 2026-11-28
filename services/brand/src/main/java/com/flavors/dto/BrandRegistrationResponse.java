package com.flavors.dto;

import com.flavors.platform.security.Role;

public record BrandRegistrationResponse(long id, String email, Role role, String cuisine, String description) {
}
