package com.massivemarketmanager.backend.auth;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/** The token from the verification e-mail and the password chosen at sign-up. */
public record VerifyRequest(
    @NotBlank @Size(max = 128) String token,
    @NotBlank @Size(max = 72) String password
) {
}
