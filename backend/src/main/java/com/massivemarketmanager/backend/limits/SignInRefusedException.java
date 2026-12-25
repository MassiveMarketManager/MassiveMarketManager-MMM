package com.massivemarketmanager.backend.limits;

import com.massivemarketmanager.backend.security.SecurityLog.Reason;
import java.time.Duration;

/**
 * Refused by {@link SignInGuard} because of wrong passwords. The reason is for the log of security events
 * only: the answer is the one of every {@link TooManyAttemptsException} and does not name the reason.
 */
public class SignInRefusedException extends TooManyAttemptsException {

  private final Reason reason;

  SignInRefusedException(Duration retryAfter, Reason reason) {
    super(retryAfter);
    this.reason = reason;
  }

  public Reason reason() {
    return reason;
  }
}
