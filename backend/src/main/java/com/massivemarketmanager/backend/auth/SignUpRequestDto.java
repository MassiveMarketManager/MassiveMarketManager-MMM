package com.massivemarketmanager.backend.auth;

import com.massivemarketmanager.backend.user.ValidEmail;
import jakarta.validation.constraints.NotBlank;

/** Sign-up needs only the address; the password is chosen with the link from the mail (#102, D16). */
public record SignUpRequestDto(
    @NotBlank @ValidEmail String email
) {
}
