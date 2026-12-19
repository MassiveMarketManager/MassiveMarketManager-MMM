package com.massivemarketmanager.backend.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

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
  private final PasswordEncoder encoder = spy(new BCryptPasswordEncoder(4));
  private AuthService service;

  @BeforeEach
  void setUp() {
    service = new AuthService(users, new UserMapperImpl(), encoder, mock(TokenService.class),
        verification, mails, TransactionOperations.withoutTransaction(), Clock.fixed(NOW, ZoneOffset.UTC));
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

  @Test
  void unknownAddressAndWrongPasswordFailTheSameWayAndBothCheckAPassword() {
    when(users.findByEmail("nobody@example.com")).thenReturn(Optional.empty());
    existing(AccountStatus.ACTIVE, "right password");
    org.mockito.Mockito.clearInvocations(encoder);

    assertThatThrownBy(() -> service.signIn(new SignInRequestDto("nobody@example.com", "whatever pw")))
        .isInstanceOf(AuthException.class).hasMessage("INVALID_CREDENTIALS");
    assertThatThrownBy(() -> service.signIn(new SignInRequestDto(EMAIL, "wrong password")))
        .isInstanceOf(AuthException.class).hasMessage("INVALID_CREDENTIALS");

    verify(encoder, times(2)).matches(any(), any());
  }

  @Test
  void pendingAccountAnswersLikeAWrongPasswordAndCostsTheSame() {
    existing(AccountStatus.PENDING, null);
    org.mockito.Mockito.clearInvocations(encoder);

    assertThatThrownBy(() -> service.signIn(new SignInRequestDto(EMAIL, "any password")))
        .isInstanceOf(AuthException.class).hasMessage("INVALID_CREDENTIALS");
    verify(encoder, times(1)).matches(any(), any());
  }

  @Test
  void aPendingAccountWithAStoredHashStillCannotSignIn() {
    existing(AccountStatus.PENDING, "known password");

    assertThatThrownBy(() -> service.signIn(new SignInRequestDto(EMAIL, "known password")))
        .isInstanceOf(AuthException.class).hasMessage("INVALID_CREDENTIALS");
  }

  @ParameterizedTest
  @EnumSource(value = AccountStatus.class, names = {"BLOCKED", "DELETED"})
  void statusIsHiddenWithoutThePassword(AccountStatus status) {
    existing(status, "right password");

    assertThatThrownBy(() -> service.signIn(new SignInRequestDto(EMAIL, "wrong password")))
        .isInstanceOf(AuthException.class).hasMessage("INVALID_CREDENTIALS");
    assertThatThrownBy(() -> service.signIn(new SignInRequestDto(EMAIL, "right password")))
        .isInstanceOf(AuthException.class).hasMessageStartingWith("ACCOUNT_");
  }
}
