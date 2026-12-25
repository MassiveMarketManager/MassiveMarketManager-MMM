package com.massivemarketmanager.backend.auth;

/**
 * The password cannot be checked now: no free slot for hashing in time, or the account changed while it
 * was checked. Answered 503, the same for every address.
 */
public class PasswordHashingBusyException extends RuntimeException {

  PasswordHashingBusyException() {
    super("the password cannot be checked now", null, false, false); // no stack trace: under load
  }
}
