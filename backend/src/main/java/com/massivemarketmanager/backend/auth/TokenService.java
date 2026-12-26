package com.massivemarketmanager.backend.auth;

import com.massivemarketmanager.backend.user.CurrentUser;
import com.massivemarketmanager.backend.user.User;
import jakarta.security.auth.message.AuthException;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

/** Sessions (one per sign-in) and the tokens issued for them. */
public interface TokenService {
  record AccessToken(String token, Instant expiresAt) {
    /** Never prints the token. */
    @Override
    public String toString() {
      return "AccessToken[token=<redacted>, expiresAt=" + expiresAt + "]";
    }
  }

  /**
   * @param sessionEndsAt when the session ends, whatever happens
   * @param maxInactivity after which it ends earlier
   */
  record Tokens(AccessToken access, String refreshToken, Instant sessionEndsAt, Duration maxInactivity, User user,
      long sessionId) {
    /** Never prints the tokens. */
    @Override
    public String toString() {
      return "Tokens[<redacted>]";
    }
  }

  /**
   * Starts a session after the password was checked. The user's other sessions go on.
   *
   * @param user with the password hash that was checked
   * @return empty if the stored hash is another one by now or the account is no longer active
   */
  Optional<Tokens> startSession(User user);

  /**
   * Exchanges a refresh token for new tokens of the same session. Never moves the end of the session.
   *
   * <p>Fails with REFRESH_TOKEN_ALREADY_EXCHANGED within a few seconds after the token was exchanged
   * (probably the same page asking twice), otherwise with INVALID_REFRESH_TOKEN. If a token is used
   * again later than that while its session is live, somebody else may have it: all sessions of the
   * user are ended.
   *
   * @param inactiveSeconds time since the last activity of the user, as the page reports it. It can
   *     only shorten how long the new tokens are valid.
   */
  Tokens refresh(String refreshToken, long inactiveSeconds) throws AuthException;

  /** Empty unless the session of the access token is live and the account active. */
  Optional<CurrentUser> findSignedIn(AccessTokens.Subject subject);

  /**
   * Ends all sessions of the user the token belongs to, also if it was already exchanged or its session
   * has been inactive for too long: a sign-out that could not reach the server is finished later, and
   * must still end the sessions on other devices. Does nothing if the token is unknown, or if its session
   * was ended or its maximum lifetime is over.
   *
   * @return the user if sessions were ended
   */
  Optional<Long> signOut(String refreshToken);

  /**
   * Ends all sessions of a user; their access tokens are refused at once. Runs only inside the caller's
   * transaction:
   *
   * <ul>
   *   <li>A new password is always set in the same transaction as this call. Otherwise a session could
   *       outlive the password it was started with.</li>
   *   <li>Whoever blocks an account has to end its sessions too. The check of every request refuses a
   *       blocked account, but without this its sessions would revive when it is unblocked.</li>
   * </ul>
   */
  void endAllSessions(Long userId);
}
