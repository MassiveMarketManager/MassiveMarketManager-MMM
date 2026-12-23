package com.massivemarketmanager.backend.auth;

import java.time.Duration;

/** The overall number of sign-ups is used up (mail quota); answered 503 for every address. */
public class SignUpClosedException extends RuntimeException {

  private final Duration retryAfter;

  SignUpClosedException(Duration retryAfter) {
    super("sign-up closed", null, false, false);
    this.retryAfter = retryAfter;
  }

  public long retryAfterSeconds() {
    return Math.max(1, retryAfter.plusMillis(999).toSeconds());
  }
}
