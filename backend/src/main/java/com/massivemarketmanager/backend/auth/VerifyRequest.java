package com.massivemarketmanager.backend.auth;

import com.massivemarketmanager.backend.user.ValidEmail;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * The token from the sign-up mail, the account's e-mail address (a leaked link alone is not
 * enough) and the password the owner chooses now. The password rule is checked by validation,
 * before anything else happens.
 */
public record VerifyRequest(
    @NotBlank @Size(max = 128) String token,
    @NotBlank @ValidEmail String email,
    @NotBlank @ValidPassword(min = Passwords.MIN_NEW_LENGTH) String password
) {
  /** Never prints the values: they are secrets or personal data, and records end up in logs. */
  @Override
  public String toString() {
    return "VerifyRequest[token=<redacted>, email=<redacted>, password=<redacted>]";
  }
}
