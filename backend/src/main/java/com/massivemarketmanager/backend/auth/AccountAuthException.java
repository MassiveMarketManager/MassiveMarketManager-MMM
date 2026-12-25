package com.massivemarketmanager.backend.auth;

import jakarta.security.auth.message.AuthException;

/**
 * An {@link AuthException} that also knows whose account it is about, for the log of security events
 * only. Answered exactly like any other: the id must not get into the message or the answer, which
 * would reveal that the address has an account.
 */
class AccountAuthException extends AuthException {

  private final Long userId;

  /** @param userId null if there is no account */
  AccountAuthException(String code, Long userId) {
    super(code);
    this.userId = userId;
  }

  Long userId() {
    return userId;
  }
}
