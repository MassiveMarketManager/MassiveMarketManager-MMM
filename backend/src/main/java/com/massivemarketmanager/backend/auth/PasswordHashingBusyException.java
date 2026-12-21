package com.massivemarketmanager.backend.auth;

/** No free slot for hashing a password in time; answered 503, the same for every address. */
public class PasswordHashingBusyException extends RuntimeException {

  PasswordHashingBusyException() {
    super("too many passwords are being checked", null, false, false); // no stack trace: under load
  }
}
