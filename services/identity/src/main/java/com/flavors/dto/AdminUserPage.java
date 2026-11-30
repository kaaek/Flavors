package com.flavors.dto;

import java.util.List;

/** One page of the admin's user list; the same shape as the search pages of the other services. */
public record AdminUserPage(List<AdminUserResponse> items, int page, int size, long totalItems) {
}
