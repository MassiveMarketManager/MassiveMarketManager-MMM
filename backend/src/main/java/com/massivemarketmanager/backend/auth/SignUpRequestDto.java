package com.massivemarketmanager.backend.auth;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record SignUpRequestDto(
    @NotBlank @Email @Size(max = 254) String email, // users.email is varchar(254)
    @NotBlank @Size(min = 8, max = 72) String password
) {
}
