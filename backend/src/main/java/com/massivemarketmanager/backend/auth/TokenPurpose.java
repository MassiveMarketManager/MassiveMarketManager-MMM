package com.massivemarketmanager.backend.auth;

/** What an e-mailed token may be used for; tokens of one purpose never work for another. */
public enum TokenPurpose {
  /** Confirm the address of a new account and choose its password; only while public sign-up is open. */
  SIGN_UP,
  /** The same for somebody we invited (#244); works whether public sign-up is open or not. */
  INVITATION,
  /** Choose a new password for an existing account (#220). */
  PASSWORD_RESET
}
