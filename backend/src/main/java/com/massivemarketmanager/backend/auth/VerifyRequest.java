package com.massivemarketmanager.backend.auth;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * The token from the sign-up mail, the account's e-mail address (a leaked link alone is not
 * enough) and the password the owner chooses now. The password rule is checked by validation,
 * before anything else happens.
 */
public record VerifyRequest(
    @NotBlank @Size(max = 128) String token,
    @NotBlank @Email @Size(max = 254) String email,
    @NotBlank @Size(min = 8, max = 72) String password
) {
}
