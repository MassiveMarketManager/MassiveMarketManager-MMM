package com.massivemarketmanager.backend.auth;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/** Sign-up needs only the address; the password is chosen with the link from the mail (#102, D16). */
public record SignUpRequestDto(
    @NotBlank @Email @Size(max = 254) String email // users.email is varchar(254)
) {
}
