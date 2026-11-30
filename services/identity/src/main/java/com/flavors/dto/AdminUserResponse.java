package com.flavors.dto;

import com.flavors.enums.Role;
import com.flavors.enums.UserStatus;

public record AdminUserResponse(long id, String email, Role role, UserStatus status) {
}
