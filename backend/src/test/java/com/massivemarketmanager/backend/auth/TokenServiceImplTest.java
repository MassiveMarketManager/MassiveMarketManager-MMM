package com.massivemarketmanager.backend.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.massivemarketmanager.backend.limits.MutableClock;
import com.massivemarketmanager.backend.user.User;
import com.massivemarketmanager.backend.user.UserRepository;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionOperations;

/** What needs no database; the rest is in SessionsPostgresTest. Valid access tokens: AccessTokensTest. */
class TokenServiceImplTest {

  private final SessionRepository sessions = mock(SessionRepository.class);
  private final RefreshTokenRepository refreshTokens = mock(RefreshTokenRepository.class);
  private final UserRepository users = mock(UserRepository.class);
  private final AccessTokens accessTokens =
      new AccessTokens("dGhlIHNlY3JldCBvZiB0aGUgdGVzdHMsIDMyIGJ5dGVzIQ==", "mmm", 900, Clock.systemUTC());
  private final RefreshTokenSigner signer =
      new RefreshTokenSigner("dGhlIHNlY3JldCBvZiB0aGUgdGVzdHMsIDMyIGJ5dGVzIQ==", Clock.systemUTC());
  private final TokenServiceImpl service = new TokenServiceImpl(sessions, refreshTokens, users, accessTokens, signer,
      TransactionOperations.withoutTransaction(), mock(ApplicationEventPublisher.class), Clock.systemUTC(),
      Duration.ofHours(4), Duration.ofHours(1));

  @Test
  void bothTokensAreTheUsersAndForTheNewSession() {
    when(users.lockForSignIn(42L, "checked")).thenReturn(Optional.of(42L));
    when(sessions.save(any())).thenAnswer(inv -> {
      Session session = inv.getArgument(0);
      ReflectionTestUtils.setField(session, "id", 420L);
      return session;
    });

    var tokens = service.startSession(User.builder().id(42L).passwordHash("checked").build()).orElseThrow();

    assertThat(accessTokens.subject(tokens.access().token())).contains(new AccessTokens.Subject(42, 420));
    assertThat(signer.read(tokens.refreshToken()))
        .contains(new RefreshTokenSigner.Genuine(420, 42, tokens.refreshToken()));
  }

  /** A negative value would put the last activity into the future. */
  @ParameterizedTest
  @ValueSource(longs = {-1, 3601, Long.MIN_VALUE, Long.MAX_VALUE})
  void anImpossibleInactivityIsRefusedAndNothingIsExchanged(long inactiveSeconds) {
    assertThatThrownBy(() -> service.refresh("t", inactiveSeconds)).hasMessage("INVALID_INACTIVITY");
    verifyNoInteractions(refreshTokens, sessions);
  }

  @ParameterizedTest
  @ValueSource(longs = {0, 3600})
  void theLimitsOfInactivityAreAccepted(long inactiveSeconds) {
    assertThatThrownBy(() -> service.refresh("unknown", inactiveSeconds)).hasMessage("INVALID_REFRESH_TOKEN");
  }

  // ----- a request that waits 12 seconds for a database connection -----

  private static final Duration WAIT = Duration.ofSeconds(12);
  private static final String HASH = SecureTokens.sha256Hex("t");

  private final MutableClock clock = new MutableClock();
  private final Instant arrivedAt = clock.instant();
  private final ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);

  private TokenServiceImpl serviceThatWaits() {
    var transactions = new TransactionOperations() {
      @Override
      public <T> T execute(TransactionCallback<T> action) {
        clock.advance(WAIT);
        return TransactionOperations.withoutTransaction().execute(action);
      }
    };
    return new TokenServiceImpl(sessions, refreshTokens, users, accessTokens, signer, transactions, events, clock,
        Duration.ofHours(4), Duration.ofHours(1));
  }

  /** Otherwise the ten seconds for a repeated request would be over before the exchange. */
  @Test
  void theExchangeCountsFromWhenItHappensAndTheActivityFromTheArrival() throws Exception {
    Instant now = arrivedAt.plus(WAIT);
    Instant activeSince = now.minus(Duration.ofHours(1));
    var session = new Session(User.builder().id(42L).build(), arrivedAt, arrivedAt.plus(Duration.ofHours(4)));
    ReflectionTestUtils.setField(session, "id", 420L);
    when(refreshTokens.exchange(any(), any(), any())).thenReturn(1);
    when(sessions.recordActivity(any(), any(), any(), any())).thenReturn(1);
    when(refreshTokens.findSession(HASH)).thenReturn(Optional.of(session));

    serviceThatWaits().refresh("t", 300);

    verify(refreshTokens).exchange(HASH, now, activeSince);
    verify(sessions).recordActivity(HASH, arrivedAt.minusSeconds(300), now, activeSince);
    verify(refreshTokens).save(argThat(t -> t.getCreatedAt().equals(now)));
  }

  /** It arrived 5 seconds after the exchange; that it then waited does not make it a theft. */
  @Test
  void aRepeatedRequestIsJudgedByItsArrival() {
    when(refreshTokens.findExchangedAt(eq(HASH), any(), any())).thenReturn(Optional.of(arrivedAt.minusSeconds(5)));
    when(refreshTokens.findUserOfLiveSession(eq(HASH), any(), any())).thenReturn(Optional.of(42L));

    assertThatThrownBy(() -> serviceThatWaits().refresh("t", 0)).hasMessage("REFRESH_TOKEN_ALREADY_EXCHANGED");

    verify(sessions, never()).endAll(any(), any());
    verifyNoInteractions(events);
  }
}
