package com.massivemarketmanager.backend.auth;

import com.massivemarketmanager.backend.user.ValidEmail;
import jakarta.validation.constraints.NotBlank;

public record ResendVerificationRequest(
    @NotBlank @ValidEmail String email
) {
}
