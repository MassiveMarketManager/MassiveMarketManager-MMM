package com.massivemarketmanager.backend.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.massivemarketmanager.backend.auth.AuthMailEvents.SignUpAttemptOnExistingAccount;
import com.massivemarketmanager.backend.auth.AuthMailEvents.VerificationMailRequested;
import com.massivemarketmanager.backend.user.AccountStatus;
import com.massivemarketmanager.backend.user.User;
import com.massivemarketmanager.backend.user.UserMapperImpl;
import com.massivemarketmanager.backend.user.UserRepository;
import jakarta.security.auth.message.AuthException;
import java.sql.SQLException;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.support.TransactionOperations;

class AuthServiceTest {

  private static final String EMAIL = "alice@example.com";

  private final UserRepository users = mock(UserRepository.class);
  private final VerificationService verification = mock(VerificationService.class);
  private final ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);
  private final PasswordEncoder encoder = spy(new BCryptPasswordEncoder(4));
  private AuthService service;

  @BeforeEach
  void setUp() {
    service = new AuthService(users, new UserMapperImpl(), encoder, mock(TokenService.class),
        verification, events, TransactionOperations.withoutTransaction());
    service.initDummyHash();
    when(verification.issueToken(any())).thenReturn(Optional.of("new-token"));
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
  void newAddressCreatesAPendingAccountWithoutAPasswordAndSendsALink() {
    when(users.findByEmailForUpdate(EMAIL)).thenReturn(Optional.empty());
    var saved = ArgumentCaptor.forClass(User.class);

    service.register(new SignUpRequestDto(" Alice@Example.com "));

    verify(users).saveAndFlush(saved.capture());
    assertThat(saved.getValue().getEmail()).isEqualTo(EMAIL);
    assertThat(saved.getValue().getAccountStatus()).isEqualTo(AccountStatus.PENDING);
    assertThat(saved.getValue().getPasswordHash()).isNull();
    verify(events).publishEvent(new VerificationMailRequested(EMAIL, "new-token"));
  }

  @Test
  void pendingAccountGetsAnotherLinkAndIsNotChanged() {
    var user = existing(AccountStatus.PENDING, null);

    service.register(new SignUpRequestDto(EMAIL));

    assertThat(user.getPasswordHash()).isNull();
    verify(verification).issueToken(user);
    verify(events).publishEvent(new VerificationMailRequested(EMAIL, "new-token"));
  }

  @Test
  void noMailWhenTheAddressReachedItsLimit() {
    existing(AccountStatus.PENDING, null);
    when(verification.issueToken(any())).thenReturn(Optional.empty());

    service.register(new SignUpRequestDto(EMAIL));

    verifyNoInteractions(events);
  }

  @Test
  void activeAccountIsNotChangedAndItsOwnerIsNotified() {
    var user = existing(AccountStatus.ACTIVE, "the owner's password");
    String hashBefore = user.getPasswordHash();

    service.register(new SignUpRequestDto(EMAIL));

    assertThat(user.getPasswordHash()).isEqualTo(hashBefore);
    verify(verification, never()).issueToken(any());
    verify(events).publishEvent(new SignUpAttemptOnExistingAccount(EMAIL));
  }

  @ParameterizedTest
  @EnumSource(value = AccountStatus.class, names = {"BLOCKED", "DELETED"})
  void blockedOrDeletedAccountGetsNothing(AccountStatus status) {
    existing(status, "pw");

    service.register(new SignUpRequestDto(EMAIL));

    verifyNoInteractions(events, verification);
  }

  /** Sign-up never hashes a password any more: nothing to time. */
  @ParameterizedTest
  @EnumSource(AccountStatus.class)
  void signUpHashesNothing(AccountStatus status) {
    existing(status, "pw");
    org.mockito.Mockito.clearInvocations(encoder);

    service.register(new SignUpRequestDto(EMAIL));

    verify(encoder, never()).encode(any());
  }

  /** The race is recognised by the standard SQLState, not by the text of the database message. */
  @Test
  void aLostRaceOnTheEmailIsTheExistingAddressCaseWhateverTheMessageLanguage() {
    when(users.findByEmailForUpdate(EMAIL)).thenReturn(Optional.empty());
    when(users.saveAndFlush(any())).thenThrow(new DataIntegrityViolationException("x",
        new SQLException("FEHLER: doppelter Schlüsselwert verletzt Unique-Constraint", "23505")));

    assertThatCode(() -> service.register(new SignUpRequestDto(EMAIL))).doesNotThrowAnyException();
    verifyNoInteractions(events);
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

  /** A pending account has no password; it is checked against the in-memory dummy hash. */
  @Test
  void pendingAccountAnswersLikeAWrongPasswordAndCostsTheSame() {
    existing(AccountStatus.PENDING, null);
    org.mockito.Mockito.clearInvocations(encoder);

    assertThatThrownBy(() -> service.signIn(new SignInRequestDto(EMAIL, "any password")))
        .isInstanceOf(AuthException.class).hasMessage("INVALID_CREDENTIALS");
    verify(encoder, times(1)).matches(any(), any());
  }

  /** Even if a pending row still held a hash (data from before V3), it is never used. */
  @Test
  void aPendingAccountWithAStoredHashStillCannotSignIn() {
    existing(AccountStatus.PENDING, "known password");

    assertThatThrownBy(() -> service.signIn(new SignInRequestDto(EMAIL, "known password")))
        .isInstanceOf(AuthException.class).hasMessage("INVALID_CREDENTIALS");
  }

  /** Blocked and deleted accounts show their status only to someone who knows the password. */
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
