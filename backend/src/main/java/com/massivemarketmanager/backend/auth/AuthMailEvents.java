package com.massivemarketmanager.backend.auth;

/** Mails triggered by sign-up; sent by {@link AuthMailListener} after the transaction commits. */
final class AuthMailEvents {

  private AuthMailEvents() {
  }

  /** New or restarted registration: the link to confirm the address. */
  record VerificationMailRequested(String email, String token) {
  }

  /** Someone signed up with the address of an existing active account. */
  record SignUpAttemptOnExistingAccount(String email) {
  }
}
