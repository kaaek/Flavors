package com.flavors.dto;

import com.flavors.enums.Role;
import com.flavors.enums.UserStatus;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;

/**
 * Filters of the admin's user list (FR-F21.1). Every filter is optional: none lists every account.
 *
 * @param q part of the email, case-insensitive
 */
public record AdminUserSearch(
        @Size(max = 254, message = "The search can be at most 254 characters.") String q,
        Role role,
        UserStatus status,
        @Min(value = 0, message = "Page can't be negative.") Integer page,
        @Min(value = 1, message = "Size must be at least 1.")
        @Max(value = 50, message = "Size can't be above 50.") Integer size) {

    public static final int DEFAULT_SIZE = 20;

    public AdminUserSearch {
        q = q == null || q.isBlank() ? null : q.strip();
        page = page == null ? 0 : page;
        size = size == null ? DEFAULT_SIZE : size;
    }
}
