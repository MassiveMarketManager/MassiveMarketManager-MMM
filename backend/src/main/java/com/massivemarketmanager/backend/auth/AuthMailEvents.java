package com.massivemarketmanager.backend.auth;

/** Mails triggered by sign-up; sent by {@link AuthMailListener} after the transaction commits. */
final class AuthMailEvents {

  private AuthMailEvents() {
  }

  /** New or repeated registration of a pending address: a link to confirm it and choose a password. */
  record VerificationMailRequested(String email, String token) {
  }

  /** Someone signed up with the address of an existing active account. */
  record SignUpAttemptOnExistingAccount(String email) {
  }

  /** The address was confirmed and a password set: tell the owner, in case it was not them. */
  record AccountActivated(String email) {
  }
}
