package com.massivemarketmanager.backend.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.massivemarketmanager.backend.auth.AuthMailEvents.AccountActivated;
import com.massivemarketmanager.backend.user.AccountStatus;
import com.massivemarketmanager.backend.user.User;
import com.massivemarketmanager.backend.user.UserRepository;
import jakarta.security.auth.message.AuthException;
import java.time.Instant;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.support.TransactionOperations;

class VerificationServiceTest {

  private static final String EMAIL = "alice@example.com";
  private static final String NEW_PASSWORD = "the password the owner chooses now";

  private final EmailVerificationTokenRepository repo = mock(EmailVerificationTokenRepository.class);
  private final UserRepository users = mock(UserRepository.class);
  private final PasswordEncoder encoder = spy(new BCryptPasswordEncoder(4)); // fast for tests
  private final ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);
  private final VerificationService service = new VerificationService(
      repo, users, encoder, TransactionOperations.withoutTransaction(), events);

  /** A pending user and its sign-up link "t". */
  private EmailVerificationToken link(AccountStatus status, Instant expiresAt, boolean used) {
    var user = User.builder().id(1L).email(EMAIL).build();
    user.setAccountStatus(status);
    var token = new EmailVerificationToken();
    token.setId(10L);
    token.setTokenHash(SecureTokens.sha256Hex("t"));
    token.setPurpose(TokenPurpose.SIGN_UP);
    token.setUser(user);
    token.setCreatedAt(Instant.now().minusSeconds(60));
    token.setExpiresAt(expiresAt);
    token.setUsed(used);
    when(repo.findByTokenHashWithUser(SecureTokens.sha256Hex("t"))).thenReturn(Optional.of(token));
    when(repo.findById(10L)).thenReturn(Optional.of(token));
    when(users.findByIdForUpdate(1L)).thenReturn(Optional.of(user));
    return token;
  }

  @Test
  void theLinkHolderChoosesThePasswordAndOtherLinksBecomeVoid() throws AuthException {
    var token = link(AccountStatus.PENDING, Instant.now().plusSeconds(600), false);
    var user = token.getUser();

    service.verify("t", " Alice@Example.com ", NEW_PASSWORD);

    assertThat(user.getAccountStatus()).isEqualTo(AccountStatus.ACTIVE);
    assertThat(encoder.matches(NEW_PASSWORD, user.getPasswordHash())).isTrue();
    assertThat(token.isUsed()).isTrue();
    verify(repo).voidOtherTokens(eq(user), eq(TokenPurpose.SIGN_UP), eq(10L), any());
    verify(events).publishEvent(new AccountActivated(EMAIL));
  }

  /** Pre-registration takeover is impossible: the attacker never sets the password. */
  @Test
  void aLinkTriggeredByAnAttackerWorksForTheOwner() throws AuthException {
    var token = link(AccountStatus.PENDING, Instant.now().plusSeconds(600), false);

    service.verify("t", EMAIL, NEW_PASSWORD); // the owner, using the attacker-triggered mail

    assertThat(encoder.matches(NEW_PASSWORD, token.getUser().getPasswordHash())).isTrue();
  }

  /** A leaked link alone is useless: the account's address must be entered too. */
  @Test
  void aWrongAddressIsRejectedAndCountedAndTheLinkDiesAfterFiveTries() {
    var token = link(AccountStatus.PENDING, Instant.now().plusSeconds(600), false);

    for (int i = 0; i < VerificationService.MAX_FAILED_CHECKS; i++) {
      assertThatThrownBy(() -> service.verify("t", "guess@example.com", NEW_PASSWORD))
          .isInstanceOf(AuthException.class).hasMessage("INVALID_LINK_OR_EMAIL");
    }
    assertThat(token.getFailedChecks()).isEqualTo(VerificationService.MAX_FAILED_CHECKS);
    assertThatThrownBy(() -> service.verify("t", EMAIL, NEW_PASSWORD))
        .isInstanceOf(AuthException.class).hasMessage("INVALID_LINK");
    assertThat(token.getUser().getAccountStatus()).isEqualTo(AccountStatus.PENDING);
    assertThat(token.getUser().getPasswordHash()).isNull();
  }

  /** No password is hashed for a request without a usable link (no free work for anyone). */
  @Test
  void nothingIsHashedWithoutAUsableLinkAndTheRightAddress() {
    link(AccountStatus.PENDING, Instant.now().plusSeconds(600), false);

    assertThatThrownBy(() -> service.verify("unknown", EMAIL, NEW_PASSWORD)).isInstanceOf(AuthException.class);
    assertThatThrownBy(() -> service.verify("t", "other@example.com", NEW_PASSWORD)).isInstanceOf(AuthException.class);

    verify(encoder, never()).encode(anyString());
  }

  @Test
  void anOlderLinkAfterConfirmationSaysAlreadyConfirmed() throws AuthException {
    var token = link(AccountStatus.PENDING, Instant.now().plusSeconds(600), false);
    service.verify("t", EMAIL, NEW_PASSWORD);

    assertThatThrownBy(() -> service.check("t")).isInstanceOf(AuthException.class).hasMessage("ALREADY_CONFIRMED");
    assertThatThrownBy(() -> service.verify("t", EMAIL, "another password"))
        .isInstanceOf(AuthException.class).hasMessage("ALREADY_CONFIRMED");
    assertThat(encoder.matches(NEW_PASSWORD, token.getUser().getPasswordHash())).isTrue();
  }

  @ParameterizedTest
  @EnumSource(value = AccountStatus.class, names = {"BLOCKED", "DELETED"})
  void doesNotChangeABlockedOrDeletedAccount(AccountStatus status) {
    var user = link(status, Instant.now().plusSeconds(600), false).getUser();

    assertThatThrownBy(() -> service.verify("t", EMAIL, NEW_PASSWORD))
        .isInstanceOf(AuthException.class).hasMessage("INVALID_LINK");
    assertThat(user.getAccountStatus()).isEqualTo(status);
    assertThat(user.getPasswordHash()).isNull();
  }

  @Test
  void expiredAndUnknownLinksAndOtherPurposes() {
    var token = link(AccountStatus.PENDING, Instant.now().minusSeconds(1), false);
    assertThatThrownBy(() -> service.check("t")).hasMessage("LINK_EXPIRED");
    assertThatThrownBy(() -> service.verify("t", EMAIL, NEW_PASSWORD)).hasMessage("LINK_EXPIRED");
    assertThatThrownBy(() -> service.check("unknown")).hasMessage("INVALID_LINK");

    token.setExpiresAt(Instant.now().plusSeconds(600));
    token.setPurpose(TokenPurpose.PASSWORD_RESET); // a reset link never confirms a sign-up
    assertThatThrownBy(() -> service.verify("t", EMAIL, NEW_PASSWORD)).hasMessage("INVALID_LINK");
    assertThat(token.getUser().getAccountStatus()).isEqualTo(AccountStatus.PENDING);
  }

  /** Re-checked under the lock: a second submission that passed the first check fails. */
  @Test
  void aSecondSubmissionLosesTheRace() {
    var token = link(AccountStatus.PENDING, Instant.now().plusSeconds(600), false);
    // Between the cheap first check and the locked re-check, another request confirmed the account.
    var confirmed = User.builder().id(1L).email(EMAIL).passwordHash("set by the other request").build();
    confirmed.setAccountStatus(AccountStatus.ACTIVE);
    var used = new EmailVerificationToken();
    used.setId(10L);
    used.setPurpose(TokenPurpose.SIGN_UP);
    used.setUser(confirmed);
    used.setUsed(true);
    used.setExpiresAt(token.getExpiresAt());
    when(users.findByIdForUpdate(1L)).thenReturn(Optional.of(confirmed));
    when(repo.findById(10L)).thenReturn(Optional.of(used));

    assertThatThrownBy(() -> service.verify("t", EMAIL, NEW_PASSWORD)).hasMessage("ALREADY_CONFIRMED");
    assertThat(confirmed.getPasswordHash()).isEqualTo("set by the other request");
    verify(events, never()).publishEvent(any());
  }

  @Test
  void issuedTokenIsRandomAndOnlyItsDigestIsStored() {
    var user = User.builder().id(1L).email(EMAIL).build();
    var saved = ArgumentCaptor.forClass(EmailVerificationToken.class);

    String first = service.issueToken(user).orElseThrow();
    String second = service.issueToken(user).orElseThrow();

    verify(repo, org.mockito.Mockito.times(2)).save(saved.capture());
    assertThat(first).hasSize(43).isNotEqualTo(second);
    var stored = saved.getAllValues().get(0);
    assertThat(stored.getTokenHash()).isEqualTo(SecureTokens.sha256Hex(first)).isNotEqualTo(first);
    assertThat(stored.getPurpose()).isEqualTo(TokenPurpose.SIGN_UP);
    assertThat(stored.getExpiresAt()).isAfter(Instant.now().plus(VerificationService.TOKEN_LIFETIME).minusSeconds(5));
  }

  @Test
  @ExtendWith(OutputCaptureExtension.class)
  void noNewLinkBeyondTheLiveOrDailyLimitAndTheWarningHasNoAddress(CapturedOutput output) {
    var user = User.builder().id(1L).email(EMAIL).build();
    when(repo.countLive(eq(user), eq(TokenPurpose.SIGN_UP), any())).thenReturn((long) VerificationService.MAX_LIVE_ATTEMPTS);
    assertThat(service.issueToken(user)).isEmpty();

    when(repo.countLive(eq(user), eq(TokenPurpose.SIGN_UP), any())).thenReturn(0L);
    when(repo.countCreatedSince(eq(user), eq(TokenPurpose.SIGN_UP), any())).thenReturn((long) VerificationService.MAX_MAILS_PER_DAY);
    assertThat(service.issueToken(user)).isEmpty();

    verify(repo, never()).save(any());
    assertThat(output.getAll()).contains("Sign-up mail limit reached").contains("user id 1")
        .doesNotContain(EMAIL);
  }
}
