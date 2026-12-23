package com.massivemarketmanager.backend.auth;

/** Public sign-up is closed, accounts are created by invitation; answered 403 for every address. */
public class SignUpByInvitationException extends RuntimeException {

  SignUpByInvitationException() {
    super("sign-up by invitation", null, false, false);
  }
}
