package com.massivemarketmanager.backend.auth;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;

/**
 * Whether anybody may create an account, or only people with an invitation (#244). Read as text and
 * compared exactly: converted to a boolean, "yes" or "1" would open it as well. Everything but
 * {@value #OPEN} means closed, so a missing or misspelled value can never open sign-up.
 */
@Slf4j
class PublicSignUp {

  static final String OPEN = "open";
  static final String CLOSED = "closed";

  private final boolean open;

  PublicSignUp(@Value("${app.auth.public-sign-up:}") String value) {
    open = OPEN.equals(value);
    if (!open && !value.isEmpty() && !CLOSED.equals(value)) {
      log.warn("app.auth.public-sign-up is neither \"{}\" nor \"{}\": public sign-up stays closed", OPEN, CLOSED);
    }
  }

  boolean isOpen() {
    return open;
  }

  /** While closed, links from an earlier public sign-up are neither sent nor accepted. */
  boolean accepts(TokenPurpose purpose) {
    return open || purpose != TokenPurpose.SIGN_UP;
  }
}
