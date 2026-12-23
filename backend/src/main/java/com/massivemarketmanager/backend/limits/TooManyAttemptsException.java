package com.massivemarketmanager.backend.limits;

import java.time.Duration;

/** A limit is used up; answered 429 with the time to wait, never saying which limit or address. */
public class TooManyAttemptsException extends RuntimeException {

  private final Duration retryAfter;

  public TooManyAttemptsException(Duration retryAfter) {
    super("too many attempts", null, false, false); // no stack trace: anyone can cause these
    this.retryAfter = retryAfter;
  }

  /** Whole seconds, at least one. */
  public long retryAfterSeconds() {
    return seconds(retryAfter);
  }

  static long seconds(Duration wait) {
    return Math.max(1, wait.plusMillis(999).toSeconds());
  }
}
