package com.flavors.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record SuspendUserRequest(
        @NotBlank(message = "Enter a reason for the suspension.")
        @Size(max = 1000, message = "The reason must be at most 1,000 characters.") String reason) {
}
