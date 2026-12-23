package com.massivemarketmanager.backend.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.massivemarketmanager.backend.limits.KnownDevices;
import com.massivemarketmanager.backend.limits.LimitProps;
import com.massivemarketmanager.backend.limits.Limiter;
import com.massivemarketmanager.backend.limits.SignInGuard;
import com.massivemarketmanager.backend.limits.TooManyAttemptsException;
import com.massivemarketmanager.backend.user.AccountStatus;
import com.massivemarketmanager.backend.user.User;
import com.massivemarketmanager.backend.user.UserMapperImpl;
import com.massivemarketmanager.backend.user.UserRepository;
import jakarta.security.auth.message.AuthException;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.support.TransactionOperations;

class AuthServiceTest {

  private static final String EMAIL = "alice@example.com";
  private static final Instant NOW = Instant.parse("2026-12-18T12:00:00Z");

  private final UserRepository users = mock(UserRepository.class);
  private final VerificationService verification = mock(VerificationService.class);
  private final AuthMailOutbox mails = mock(AuthMailOutbox.class);
  private final TokenService tokenService = mock(TokenService.class);
  private final PasswordEncoder encoder = spy(new BCryptPasswordEncoder(4));
  private static final String CLIENT = "203.0.113.7";
  private final Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
  private final Limiter limiter = spy(new Limiter(LimitProps.defaults()));
  private final SignInGuard guard = new SignInGuard(limiter, LimitProps.defaults());
  private final KnownDevices devices = new KnownDevices("dGhlIHNlY3JldCBvZiB0aGUgdGVzdHMsIDMyIGJ5dGVzIQ==", clock);
  private AuthService service;

  @BeforeEach
  void setUp() {
    service = new AuthService(users, new UserMapperImpl(), encoder, tokenService,
        verification, guard, devices, mails, TransactionOperations.withoutTransaction(), Clock.fixed(NOW, ZoneOffset.UTC));
    service.initDummyHash();
    when(verification.issueLink(any())).thenReturn(true);
    when(users.tryLockSignUp(anyString())).thenReturn(true);
  }

  private User existing(AccountStatus status, String password) {
    var user = User.builder().id(1L).email(EMAIL)
        .passwordHash(password == null ? null : encoder.encode(password)).build();
    user.setAccountStatus(status);
    when(users.findByEmailForUpdate(EMAIL)).thenReturn(Optional.of(user));
    when(users.findByEmail(EMAIL)).thenReturn(Optional.of(user));
    return user;
  }

  @Test
  void newAddressCreatesAPendingAccountWithoutAPasswordAndALink() {
    when(users.findByEmailForUpdate(EMAIL)).thenReturn(Optional.empty());
    var saved = ArgumentCaptor.forClass(User.class);

    service.register(new SignUpRequestDto(" Alice@Example.com "));

    verify(users).saveAndFlush(saved.capture());
    assertThat(saved.getValue().getEmail()).isEqualTo(EMAIL);
    assertThat(saved.getValue().getAccountStatus()).isEqualTo(AccountStatus.PENDING);
    assertThat(saved.getValue().getPasswordHash()).isNull();
    verify(verification).issueLink(saved.getValue());
  }

  @Test
  void pendingAccountGetsAnotherLinkAndIsNotChanged() {
    var user = existing(AccountStatus.PENDING, null);

    service.register(new SignUpRequestDto(EMAIL));

    assertThat(user.getPasswordHash()).isNull();
    verify(verification).issueLink(user);
  }

  /** At most one notice per day, remembered in the database (survives restarts). */
  @Test
  void activeAccountGetsAtMostOneNoticePerDay() {
    var user = existing(AccountStatus.ACTIVE, "the owner's password");
    String hashBefore = user.getPasswordHash();

    service.register(new SignUpRequestDto(EMAIL));
    service.register(new SignUpRequestDto(EMAIL));

    verify(mails, times(1)).signUpNotice(EMAIL);
    assertThat(user.getLastSignUpNoticeAt()).isEqualTo(NOW);
    assertThat(user.getPasswordHash()).isEqualTo(hashBefore);
    verify(verification, never()).issueLink(any());

    user.setLastSignUpNoticeAt(NOW.minus(AuthService.NOTICE_INTERVAL));
    service.register(new SignUpRequestDto(EMAIL));
    verify(mails, times(2)).signUpNotice(EMAIL);
  }

  @ParameterizedTest
  @EnumSource(value = AccountStatus.class, names = {"BLOCKED", "DELETED"})
  void blockedOrDeletedAccountGetsNothing(AccountStatus status) {
    existing(status, "pw");

    service.register(new SignUpRequestDto(EMAIL));

    verifyNoInteractions(mails, verification);
  }

  @ParameterizedTest
  @EnumSource(AccountStatus.class)
  void signUpHashesNothing(AccountStatus status) {
    existing(status, "pw");
    org.mockito.Mockito.clearInvocations(encoder);

    service.register(new SignUpRequestDto(EMAIL));

    verify(encoder, never()).encode(any());
  }

  /** Another sign-up of the same address holds the sign-up lock: this one does nothing at all. */
  @Test
  void aSignUpThatDoesNotGetTheLockDoesNothing() {
    when(users.tryLockSignUp(EMAIL)).thenReturn(false);

    assertThatCode(() -> service.register(new SignUpRequestDto(EMAIL))).doesNotThrowAnyException();
    verify(users, never()).findByEmailForUpdate(anyString());
    verify(users, never()).saveAndFlush(any());
    verifyNoInteractions(mails, verification);
  }

  /** The race is recognised by the standard SQLState, not by the text of the database message. */
  @Test
  void aLostRaceOnTheEmailIsTheExistingAddressCaseWhateverTheMessageLanguage() {
    when(users.findByEmailForUpdate(EMAIL)).thenReturn(Optional.empty());
    when(users.saveAndFlush(any())).thenThrow(new DataIntegrityViolationException("x",
        new SQLException("FEHLER: doppelter Schlüsselwert verletzt Unique-Constraint", "23505")));

    assertThatCode(() -> service.register(new SignUpRequestDto(EMAIL))).doesNotThrowAnyException();
    verifyNoInteractions(mails, verification);
  }

  @Test
  void anyOtherIntegrityViolationIsNotHidden() {
    when(users.findByEmailForUpdate(EMAIL)).thenReturn(Optional.empty());
    when(users.saveAndFlush(any())).thenThrow(new DataIntegrityViolationException("x",
        new SQLException("not null violation", "23502")));

    assertThatThrownBy(() -> service.register(new SignUpRequestDto(EMAIL)))
        .isInstanceOf(DataIntegrityViolationException.class);
  }

  /** Only the hash that was checked may be replaced; saving the whole user could undo other changes. */
  @Test
  void anOldHashIsReplacedOnlyIfItIsStillTheCheckedOne() throws AuthException {
    String checked = existing(AccountStatus.ACTIVE, "right password").getPasswordHash();
    issuesTokens();
    org.mockito.Mockito.doReturn(true).when(encoder).upgradeEncoding(checked);

    service.signIn(new SignInRequestDto(EMAIL, "right password"), CLIENT, null);

    verify(users).replacePasswordHash(eq(1L), eq(checked), org.mockito.ArgumentMatchers.argThat(
        upgraded -> !upgraded.equals(checked) && encoder.matches("right password", upgraded)));
    verify(users, never()).save(any());
  }

  /** The password was right: no free slot for the upgrade must not turn into a refusal. */
  @Test
  void signInSucceedsWhenThereIsNoSlotForTheUpgrade() throws AuthException {
    String checked = existing(AccountStatus.ACTIVE, "right password").getPasswordHash();
    issuesTokens();
    org.mockito.Mockito.doReturn(true).when(encoder).upgradeEncoding(checked);
    org.mockito.Mockito.doThrow(new PasswordHashingBusyException()).when(encoder).encode("right password");

    assertThat(service.signIn(new SignInRequestDto(EMAIL, "right password"), CLIENT, null).tokens().accessToken()).isEqualTo("a");
    verify(users, never()).replacePasswordHash(any(), any(), any());
  }

  private void wrongPasswords(int count) {
    for (int i = 0; i < count; i++) {
      assertThatThrownBy(() -> service.signIn(new SignInRequestDto(EMAIL, "wrong password"), CLIENT, null))
          .hasMessage("INVALID_CREDENTIALS");
    }
  }

  @Test
  void afterFiveWrongPasswordsEvenTheRightOneHasToWaitAndIsNotChecked() {
    existing(AccountStatus.ACTIVE, "right password");
    wrongPasswords(5);
    org.mockito.Mockito.clearInvocations(encoder);

    assertThatThrownBy(() -> service.signIn(new SignInRequestDto(EMAIL, "right password"), CLIENT, null))
        .isInstanceOf(TooManyAttemptsException.class);
    verify(encoder, never()).matches(any(), any());
  }

  /** D10: a neighbour behind the same address uses up the attempts, the owner's own device still gets in. */
  @Test
  void theOwnersDeviceGetsInAlthoughOthersUsedUpTheAttempts() throws AuthException {
    var owner = existing(AccountStatus.ACTIVE, "right password");
    issuesTokens();
    var cookie = devices.read(service.signIn(new SignInRequestDto(EMAIL, "right password"), CLIENT, null).device().getValue());
    wrongPasswords(5);

    assertThat(service.signIn(new SignInRequestDto(EMAIL, "right password"), CLIENT, cookie).tokens()).isNotNull();
    owner.setPasswordHash(encoder.encode("a changed password")); // ends every known device
    assertThatThrownBy(() -> service.signIn(new SignInRequestDto(EMAIL, "a changed password"), CLIENT, cookie))
        .isInstanceOf(TooManyAttemptsException.class);
  }

  /** A refusal must not take longer for addresses that exist: no hash hides the time of the query. */
  @Test
  void aRefusedSignInDoesNotAskTheDatabase() {
    existing(AccountStatus.ACTIVE, "right password");
    wrongPasswords(5);
    org.mockito.Mockito.clearInvocations(users);

    assertThatThrownBy(() -> service.signIn(new SignInRequestDto(EMAIL, "right password"), CLIENT, null))
        .isInstanceOf(TooManyAttemptsException.class);
    assertThat(givenBack()).isEqualTo(1);
    var strangersCookie = devices.read(devices.cookie(User.builder().id(66L).email("stranger@example.com").passwordHash("h").build()).getValue());
    assertThatThrownBy(() -> service.signIn(new SignInRequestDto(EMAIL, "right password"), CLIENT, strangersCookie))
        .isInstanceOf(TooManyAttemptsException.class);
    org.mockito.Mockito.verifyNoInteractions(users);
    assertThat(givenBack()).as("the cookie has paid, not the client").isEqualTo(1);
  }

  /** Its cookie has paid for the request, so the client must not get anything back during a pause. */
  @Test
  void aDeviceFromBeforeAPasswordChangeCountsLikeAStranger() {
    var user = existing(AccountStatus.ACTIVE, "right password");
    var old = devices.read(devices.cookie(User.builder().id(1L).email(EMAIL).passwordHash("old hash").build()).getValue());
    assertThat(devices.isFor(old, user.getEmail())).isTrue();
    wrongPasswords(5);

    assertThatThrownBy(() -> service.signIn(new SignInRequestDto(EMAIL, "right password"), CLIENT, old))
        .isInstanceOf(TooManyAttemptsException.class);
    assertThat(givenBack()).isZero();
  }

  private long givenBack() {
    return org.mockito.Mockito.mockingDetails(limiter).getInvocations().stream()
        .filter(i -> i.getMethod().getName().equals("giveBack")).count();
  }

  @Test
  void theRightPasswordStartsTheCountAgain() throws AuthException {
    existing(AccountStatus.ACTIVE, "right password");
    issuesTokens();
    for (int round = 0; round < 3; round++) {
      wrongPasswords(4);
      service.signIn(new SignInRequestDto(EMAIL, "right password"), CLIENT, null);
    }
  }

  @Test
  void aBusyServerDoesNotCountAsAWrongPassword() {
    existing(AccountStatus.ACTIVE, "right password");
    org.mockito.Mockito.doThrow(new PasswordHashingBusyException()).when(encoder).matches(eq("wrong password"), any());
    for (int i = 0; i < 30; i++) {
      assertThatThrownBy(() -> service.signIn(new SignInRequestDto(EMAIL, "wrong password"), CLIENT, null))
          .isInstanceOf(PasswordHashingBusyException.class);
    }
    org.mockito.Mockito.doReturn(false).when(encoder).matches(eq("wrong password"), any());

    wrongPasswords(5);
  }

  /** The cookie is bound to the stored hash, which has just been replaced by a stronger one. */
  @Test
  void theDeviceStaysKnownWhenItsSignInUpgradedTheHash() throws AuthException {
    var owner = existing(AccountStatus.ACTIVE, "right password");
    issuesTokens();
    org.mockito.Mockito.doReturn(true).when(encoder).upgradeEncoding(owner.getPasswordHash());
    var stored = new java.util.concurrent.atomic.AtomicReference<String>();
    when(users.replacePasswordHash(any(), any(), any())).thenAnswer(inv -> {
      stored.set(inv.getArgument(2));
      return 1;
    });

    var device = devices.read(service.signIn(new SignInRequestDto(EMAIL, "right password"), CLIENT, null).device().getValue());

    assertThat(devices.isCurrent(device, User.builder().id(1L).passwordHash(stored.get()).build())).isTrue();
  }

  /** At the limit every address is refused alike: unknown, pending, active, blocked. */
  @Test
  void atTheHashingLimitEveryAddressIsRefusedAlike() throws Exception {
    var holds = new java.util.concurrent.CountDownLatch(1);
    var release = new java.util.concurrent.CountDownLatch(1);
    var full = new BoundedPasswordEncoder(encoder, 1, 0, java.time.Duration.ZERO);
    var limited = new AuthService(users, new UserMapperImpl(), full, tokenService, verification, guard, devices, mails,
        TransactionOperations.withoutTransaction(), Clock.fixed(NOW, ZoneOffset.UTC));
    limited.initDummyHash();
    org.mockito.Mockito.doAnswer(inv -> {
      holds.countDown();
      release.await(10, java.util.concurrent.TimeUnit.SECONDS);
      return "hash";
    }).when(encoder).encode("occupies the slot");
    var other = Thread.ofVirtual().start(() -> full.encode("occupies the slot"));
    assertThat(holds.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
    try {
      assertThatThrownBy(() -> limited.signIn(new SignInRequestDto("nobody@example.com", "any password"), CLIENT, null))
          .isInstanceOf(PasswordHashingBusyException.class);
      for (AccountStatus status : AccountStatus.values()) {
        existing(status, status == AccountStatus.PENDING ? null : "right password");
        assertThatThrownBy(() -> limited.signIn(new SignInRequestDto(EMAIL, "right password"), CLIENT, null))
            .as(status.name()).isInstanceOf(PasswordHashingBusyException.class);
      }
    } finally {
      release.countDown();
      other.join();
    }
  }

  private void issuesTokens() {
    when(tokenService.createAccessToken(any())).thenReturn(new TokenService.AccessToken("a", NOW));
    when(tokenService.rotateRefreshToken(any())).thenReturn(new TokenService.RefreshTokenView("r", NOW));
  }

  @Test
  void unknownAddressAndWrongPasswordFailTheSameWayAndBothCheckAPassword() {
    when(users.findByEmail("nobody@example.com")).thenReturn(Optional.empty());
    existing(AccountStatus.ACTIVE, "right password");
    org.mockito.Mockito.clearInvocations(encoder);

    assertThatThrownBy(() -> service.signIn(new SignInRequestDto("nobody@example.com", "whatever pw"), CLIENT, null))
        .isInstanceOf(AuthException.class).hasMessage("INVALID_CREDENTIALS");
    assertThatThrownBy(() -> service.signIn(new SignInRequestDto(EMAIL, "wrong password"), CLIENT, null))
        .isInstanceOf(AuthException.class).hasMessage("INVALID_CREDENTIALS");

    verify(encoder, times(2)).matches(any(), any());
  }

  @Test
  void pendingAccountAnswersLikeAWrongPasswordAndCostsTheSame() {
    existing(AccountStatus.PENDING, null);
    org.mockito.Mockito.clearInvocations(encoder);

    assertThatThrownBy(() -> service.signIn(new SignInRequestDto(EMAIL, "any password"), CLIENT, null))
        .isInstanceOf(AuthException.class).hasMessage("INVALID_CREDENTIALS");
    verify(encoder, times(1)).matches(any(), any());
  }

  @Test
  void aPendingAccountWithAStoredHashStillCannotSignIn() {
    existing(AccountStatus.PENDING, "known password");

    assertThatThrownBy(() -> service.signIn(new SignInRequestDto(EMAIL, "known password"), CLIENT, null))
        .isInstanceOf(AuthException.class).hasMessage("INVALID_CREDENTIALS");
  }

  @ParameterizedTest
  @EnumSource(value = AccountStatus.class, names = {"BLOCKED", "DELETED"})
  void statusIsHiddenWithoutThePassword(AccountStatus status) {
    existing(status, "right password");

    assertThatThrownBy(() -> service.signIn(new SignInRequestDto(EMAIL, "wrong password"), CLIENT, null))
        .isInstanceOf(AuthException.class).hasMessage("INVALID_CREDENTIALS");
    assertThatThrownBy(() -> service.signIn(new SignInRequestDto(EMAIL, "right password"), CLIENT, null))
        .isInstanceOf(AuthException.class).hasMessageStartingWith("ACCOUNT_");
  }
}
