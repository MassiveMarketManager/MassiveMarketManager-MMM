package com.massivemarketmanager.backend.auth;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record RefreshRequestDto(
    @NotBlank @Size(max = 128) String refreshToken // tokens are 43 characters
) {
  /** Never prints the values: they are secrets or personal data, and records end up in logs. */
  @Override
  public String toString() {
    return "RefreshRequestDto[refreshToken=<redacted>]";
  }
}
