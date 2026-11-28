package com.flavors.mapper;

import com.flavors.dto.MeResponse;
import com.flavors.enums.Role;
import com.flavors.platform.security.CurrentUser;
import org.springframework.stereotype.Component;

/** Converts the logged-in user into what the API sends out. Controllers use mappers, so they never build DTOs by hand. */
@Component
public class MeMapper {

    public MeResponse toResponse(CurrentUser user) {
        return new MeResponse(user.getId(), user.getUsername(), Role.valueOf(user.getRole().name()));
    }

    public MeResponse toResponse(long id, String email, Role role) {
        return new MeResponse(id, email, role);
    }
}
