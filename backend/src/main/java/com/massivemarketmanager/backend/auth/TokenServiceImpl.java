package com.massivemarketmanager.backend.auth;

import com.massivemarketmanager.backend.user.CurrentUser;
import com.massivemarketmanager.backend.user.User;
import com.massivemarketmanager.backend.user.UserRepository;
import jakarta.security.auth.message.AuthException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionOperations;

/**
 * Order of the row locks, so that no two transactions wait for each other: the user, then its sessions
 * (sign-in, ending all sessions); or one refresh token, then its session (refresh). The clean-up locks
 * the other way round, a session and then its tokens. That is safe only because it touches nothing but
 * sessions that expired more than {@link #RETENTION} ago.
 */
@Slf4j
@Service
public class TokenServiceImpl implements TokenService {

  /** Used again within this time after its exchange, a token is refused without ending anything. */
  static final Duration REPEAT_WINDOW = Duration.ofSeconds(10);

  /** Expired sessions are deleted this much later: far from anything that still changes a session. */
  static final Duration RETENTION = Duration.ofHours(1);

  private final SessionRepository sessions;
  private final RefreshTokenRepository refreshTokens;
  private final UserRepository users;
  private final AccessTokens accessTokens;
  private final RefreshTokenSigner refreshTokenSigner;
  private final TransactionOperations transactions;
  private final ApplicationEventPublisher events;
  private final Clock clock;
  private final Duration maxLifetime;
  private final Duration maxInactivity;

  public TokenServiceImpl(SessionRepository sessions, RefreshTokenRepository refreshTokens, UserRepository users,
      AccessTokens accessTokens, RefreshTokenSigner refreshTokenSigner, TransactionOperations transactions,
      ApplicationEventPublisher events, Clock clock,
      @Value("${app.session.max-lifetime}") Duration maxLifetime,
      @Value("${app.session.max-inactivity}") Duration maxInactivity) {
    this.sessions = sessions;
    this.refreshTokens = refreshTokens;
    this.users = users;
    this.accessTokens = accessTokens;
    this.refreshTokenSigner = refreshTokenSigner;
    this.transactions = transactions;
    this.events = events;
    this.clock = clock;
    this.maxLifetime = maxLifetime;
    this.maxInactivity = maxInactivity;
  }

  @Override
  public Optional<Tokens> startSession(User user) {
    Instant now = clock.instant();
    return transactions.execute(status ->
        // Waits for a password change or "end all" that is running, and compares the hash after it.
        users.lockForSignIn(user.getId(), user.getPasswordHash())
            .map(_ -> issue(sessions.save(new Session(user, now, now.plus(maxLifetime))), now)));
  }

  @Override
  public Tokens refresh(String refreshToken, long inactiveSeconds) throws AuthException {
    if (inactiveSeconds < 0 || inactiveSeconds > maxInactivity.toSeconds()) {
      throw new AuthException("INVALID_INACTIVITY"); // a negative value would lengthen the session
    }
    Instant arrivedAt = clock.instant();
    String hash = SecureTokens.sha256Hex(refreshToken);
    Tokens tokens = transactions.execute(status -> {
      // Read again: the request may have waited for a database connection. With the time of its arrival
      // the REPEAT_WINDOW would be partly over before the token is exchanged.
      Instant now = clock.instant();
      if (refreshTokens.exchange(hash, now, activeSince(now)) == 0) {
        return null;
      }
      // Not certain although the exchange has just looked at the session: it could have been ended
      // since. This statement waits for that and locks the session, so it cannot end before the commit.
      // The activity counts from the arrival: waiting is none.
      if (sessions.recordActivity(hash, arrivedAt.minusSeconds(inactiveSeconds), now, activeSince(now)) == 0) {
        status.setRollbackOnly();
        return null;
      }
      return issue(refreshTokens.findSession(hash).orElseThrow(), now);
    });
    if (tokens == null) {
      throw refused(hash, arrivedAt); // its own waiting must not make a repeated request look like a theft
    }
    return tokens;
  }

  /** New tokens for a session whose row this transaction has locked or created. */
  private Tokens issue(Session session, Instant now) {
    Instant inactiveAt = session.getLastActivityAt().plus(maxInactivity);
    Instant end = inactiveAt.isBefore(session.getExpiresAt()) ? inactiveAt : session.getExpiresAt();
    Long userId = session.getUser().getId();
    String refreshToken = refreshTokenSigner.issue(session.getId(), userId, session.getExpiresAt());
    refreshTokens.save(RefreshToken.builder()
        .session(session)
        .tokenHash(SecureTokens.sha256Hex(refreshToken))
        .createdAt(now)
        .expiresAt(end)
        .build());
    return new Tokens(accessTokens.create(userId, session.getId(), end), refreshToken, session.getExpiresAt(),
        maxInactivity, session.getUser(), session.getId());
  }

  /** Why a token was not exchanged; ends all sessions of the user if it was used a second time. */
  private AuthException refused(String hash, Instant now) {
    Instant exchangedAt = refreshTokens.findExchangedAt(hash, now, activeSince(now)).orElse(null);
    if (exchangedAt != null) {
      if (!exchangedAt.isBefore(now.minus(REPEAT_WINDOW))) {
        return new AuthException("REFRESH_TOKEN_ALREADY_EXCHANGED");
      }
      endAllSessionsOfTokenUser(hash, now).ifPresent(userId -> {
        // Neutral: it can also be a browser that never received the answer to its last refresh.
        log.warn("A refresh token was used again after its exchange: all sessions of user id {} were ended", userId);
        publishReuse(userId, now);
      });
    }
    return new AuthException("INVALID_REFRESH_TOKEN");
  }

  /** The sessions have ended already: a listener that fails must not turn the answer into an error 500. */
  private void publishReuse(Long userId, Instant now) {
    try {
      events.publishEvent(new RefreshTokenReused(userId, now));
    } catch (RuntimeException e) {
      log.error("The event about the refresh token of user id {} was not handled", userId, e);
    }
  }

  @Override
  public Optional<CurrentUser> findSignedIn(AccessTokens.Subject subject) {
    Instant now = clock.instant();
    return sessions.findSignedIn(subject.userId(), subject.sessionId(), now, activeSince(now));
  }

  @Override
  public Optional<Long> signOut(String refreshToken) {
    return endAllSessionsOfTokenUser(SecureTokens.sha256Hex(refreshToken), clock.instant());
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public void endAllSessions(Long userId) {
    users.lockById(userId); // a sign-in with the old password has either finished or will compare the hash after us
    sessions.endAll(userId, clock.instant());
  }

  /**
   * For a sign-out inactivity does not matter (TokenService). The alarm has already checked with the same
   * {@code now} that the session is live, and its last activity never moves back.
   *
   * @return the user, if the token's session was open and all sessions were ended because of that
   */
  private Optional<Long> endAllSessionsOfTokenUser(String hash, Instant now) {
    return transactions.execute(status -> {
      Long userId = refreshTokens.findUserOfOpenSession(hash, now).orElse(null);
      if (userId == null) {
        return Optional.<Long>empty();
      }
      users.lockById(userId);
      // Again under the lock: the session may have ended while waiting for it. Then the others are
      // newer sign-ins, and an old token must not end them.
      return refreshTokens.findUserOfOpenSession(hash, now)
          .filter(id -> sessions.endAll(id, now) > 0);
    });
  }

  @Scheduled(fixedDelayString = "PT1H", initialDelayString = "PT7M")
  @Transactional
  public void deleteExpiredSessions() {
    sessions.deleteExpiredBefore(clock.instant().minus(RETENTION));
  }

  private Instant activeSince(Instant now) {
    return now.minus(maxInactivity);
  }
}
