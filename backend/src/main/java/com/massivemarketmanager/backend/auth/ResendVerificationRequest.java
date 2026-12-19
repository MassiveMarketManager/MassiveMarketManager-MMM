package com.massivemarketmanager.backend.auth;

import com.massivemarketmanager.backend.user.ValidEmail;
import jakarta.validation.constraints.NotBlank;

public record ResendVerificationRequest(
    @NotBlank @ValidEmail String email
) {
  /** Never prints the values: they are secrets or personal data, and records end up in logs. */
  @Override
  public String toString() {
    return "ResendVerificationRequest[email=<redacted>]";
  }
}
