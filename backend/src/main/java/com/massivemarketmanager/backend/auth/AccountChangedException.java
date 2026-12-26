package com.massivemarketmanager.backend.auth;

/**
 * The password was right, but the account changed during the sign-in. Its own type for the log of security
 * events only: answered exactly like every {@link PasswordHashingBusyException}, because the answer must
 * not tell that the password was right.
 */
class AccountChangedException extends PasswordHashingBusyException {

  private final Long userId;

  AccountChangedException(Long userId) {
    this.userId = userId;
  }

  Long userId() {
    return userId;
  }
}
