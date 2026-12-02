package com.flavors.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.List;

public record BrandRegistrationRequest(
        @NotBlank(message = "Business name is required.")
        @Size(max = 150, message = "Business name must be at most 150 characters.")
        String businessName,
        @NotBlank(message = "Contact person is required.")
        @Size(max = 100, message = "Contact person must be at most 100 characters.")
        String contactPerson,
        @NotBlank(message = "Email is required.")
        @Email(message = "Enter a valid email address.")
        @Size(max = 254, message = "Email must be at most 254 characters.")
        String email,
        @NotBlank(message = "Phone number is required.")
        @Pattern(regexp = "^\\+?[0-9][0-9 ()-]{5,28}$", message = "Enter a valid phone number.")
        String phone,
        @NotBlank(message = "Password is required.")
        @Size(min = 8, max = 72, message = "Password must be 8 to 72 characters.")
        String password,
        @NotEmpty(message = "Add at least one branch.")
        List<@Valid BranchRegistrationRequest> branches,
        @Size(max = 50, message = "Cuisine must be at most 50 characters.")
        String cuisine,
        @Size(max = 1000, message = "Description must be at most 1000 characters.")
        String description) {
}
