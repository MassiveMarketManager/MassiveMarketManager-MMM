package com.massivemarketmanager.backend.auth;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record RefreshRequestDto(
    @NotBlank @Size(max = 128) String refreshToken // tokens are 43 characters
) {
}
