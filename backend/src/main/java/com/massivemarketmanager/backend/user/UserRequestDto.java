package com.massivemarketmanager.backend.user;

import jakarta.validation.constraints.NotBlank;

public record UserRequestDto(
        @NotBlank @ValidEmail String email,
        @NotBlank String passwordHash
) {
  /** Never prints the values: they are secrets or personal data, and records end up in logs. */
  @Override
  public String toString() {
    return "UserRequestDto[email=<redacted>, passwordHash=<redacted>]";
  }
}
