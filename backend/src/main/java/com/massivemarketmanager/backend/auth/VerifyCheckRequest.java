package com.massivemarketmanager.backend.auth;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/** Checks whether a sign-up link can still be used, without using it. */
public record VerifyCheckRequest(
    @NotBlank @Size(max = 128) String token
) {
}
