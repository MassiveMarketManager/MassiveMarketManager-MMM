package com.massivemarketmanager.backend.auth;

import static org.assertj.core.api.Assertions.assertThat;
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
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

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
        verification, events);
    service.initDummyHash();
    when(verification.issueToken(any())).thenReturn("new-token");
  }

  private User existing(AccountStatus status, String password) {
    var user = User.builder().id(1L).email(EMAIL).passwordHash(encoder.encode(password)).build();
    user.setAccountStatus(status);
    when(users.findByEmail(EMAIL)).thenReturn(Optional.of(user));
    return user;
  }

  @Test
  void newAddressCreatesAPendingAccountAndSendsTheLink() {
    when(users.findByEmail(EMAIL)).thenReturn(Optional.empty());

    service.register(new SignUpRequestDto(" Alice@Example.com ", "a long enough password"));

    verify(users).saveAndFlush(any(User.class));
    verify(events).publishEvent(new VerificationMailRequested(EMAIL, "new-token"));
  }

  @Test
  void pendingAccountRestartsWithTheNewPasswordAndANewLink() {
    var user = existing(AccountStatus.PENDING, "the squatter's password");

    service.register(new SignUpRequestDto(EMAIL, "the owner's password"));

    assertThat(encoder.matches("the owner's password", user.getPasswordHash())).isTrue();
    assertThat(encoder.matches("the squatter's password", user.getPasswordHash())).isFalse();
    verify(verification).issueToken(user);
    verify(events).publishEvent(new VerificationMailRequested(EMAIL, "new-token"));
  }

  @Test
  void activeAccountIsNotChangedAndItsOwnerIsNotified() {
    var user = existing(AccountStatus.ACTIVE, "the owner's password");
    String hashBefore = user.getPasswordHash();

    service.register(new SignUpRequestDto(EMAIL, "someone else's password"));

    assertThat(user.getPasswordHash()).isEqualTo(hashBefore);
    verify(verification, never()).issueToken(any());
    verify(events).publishEvent(new SignUpAttemptOnExistingAccount(EMAIL));
  }

  @ParameterizedTest
  @EnumSource(value = AccountStatus.class, names = {"BLOCKED", "DELETED"})
  void blockedOrDeletedAccountGetsNothing(AccountStatus status) {
    var user = existing(status, "pw");
    String hashBefore = user.getPasswordHash();

    service.register(new SignUpRequestDto(EMAIL, "another password"));

    assertThat(user.getPasswordHash()).isEqualTo(hashBefore);
    verifyNoInteractions(events, verification);
  }

  /** Timing: the password is hashed whether or not the address is known. */
  @ParameterizedTest
  @EnumSource(AccountStatus.class)
  void passwordIsHashedForEveryKindOfAddress(AccountStatus status) {
    existing(status, "pw");
    org.mockito.Mockito.clearInvocations(encoder);

    service.register(new SignUpRequestDto(EMAIL, "another password"));

    verify(encoder, times(1)).encode("another password");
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

  /** The account status is revealed only to someone who knows the password. */
  @ParameterizedTest
  @EnumSource(value = AccountStatus.class, names = {"PENDING", "BLOCKED", "DELETED"})
  void statusIsHiddenWithoutThePassword(AccountStatus status) {
    existing(status, "right password");

    assertThatThrownBy(() -> service.signIn(new SignInRequestDto(EMAIL, "wrong password")))
        .isInstanceOf(AuthException.class).hasMessage("INVALID_CREDENTIALS");
    assertThatThrownBy(() -> service.signIn(new SignInRequestDto(EMAIL, "right password")))
        .isInstanceOf(AuthException.class).hasMessageStartingWith("ACCOUNT_");
  }
}
