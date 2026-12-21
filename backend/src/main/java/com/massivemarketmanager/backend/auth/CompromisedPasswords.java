package com.massivemarketmanager.backend.auth;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * Whether a new password is too well known to be accepted (NIST SP 800-63B-4). The local list
 * always decides first and needs no network; the breach database is asked in addition.
 */
@Component
@RequiredArgsConstructor
class CompromisedPasswords {

  private final PasswordBlocklist blocklist;
  private final PwnedPasswords pwned;

  /** @param email normalised address of the account */
  boolean contains(String password, String email) {
    return blocklist.contains(password, email) || pwned.contains(password);
  }
}
