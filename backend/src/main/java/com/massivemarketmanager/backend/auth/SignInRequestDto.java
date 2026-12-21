package com.massivemarketmanager.backend.auth;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.massivemarketmanager.backend.user.ValidEmail;
import jakarta.validation.constraints.*;

import java.util.UUID;
import java.util.Map;

@JsonIgnoreProperties(ignoreUnknown = true)
public record SignInRequestDto(
        @NotBlank @ValidEmail String email,
        @NotBlank @ValidPassword String password // no minimum: too short is just wrong
        // @NotNull UUID deviceId,
        // @Size(max = 32) Map<@NotBlank String, @Size(max = 128) String> metadata
) {
  /** Never prints the values: they are secrets or personal data, and records end up in logs. */
  @Override
  public String toString() {
    return "SignInRequestDto[email=<redacted>, password=<redacted>]";
  }
}
