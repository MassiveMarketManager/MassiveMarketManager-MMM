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

import com.massivemarketmanager.backend.user.AccountStatus;
import com.massivemarketmanager.backend.user.User;
import com.massivemarketmanager.backend.user.UserRepository;
import jakarta.security.auth.message.AuthException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.support.TransactionOperations;

class VerificationServiceTest {

  private static final String EMAIL = "alice@example.com";
  private static final String NEW_PASSWORD = "the password the owner chooses now";
  private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-18T12:00:00Z"), ZoneOffset.UTC);

  private final EmailVerificationTokenRepository repo = mock(EmailVerificationTokenRepository.class);
  private final UserRepository users = mock(UserRepository.class);
  private final RefreshTokenRepository refreshTokens = mock(RefreshTokenRepository.class);
  private final PwnedPasswords pwned = mock(PwnedPasswords.class);
  private final PasswordEncoder encoder = spy(new BCryptPasswordEncoder(4)); // fast for tests
  private final AuthMailOutbox mails = mock(AuthMailOutbox.class);
  private final VerificationService service = service(PublicSignUp.OPEN);

  private VerificationService service(String publicSignUp) {
    return new VerificationService(repo, users, refreshTokens, new PasswordBlocklist(), pwned, encoder,
        TransactionOperations.withoutTransaction(), mails, new PublicSignUp(publicSignUp), CLOCK);
  }

  private Instant now() {
    return CLOCK.instant();
  }

  /** A user in the given status and its sign-up link "t". */
  private EmailVerificationToken link(AccountStatus status, Instant expiresAt, boolean used) {
    var user = User.builder().id(1L).email(EMAIL).build();
    user.setAccountStatus(status);
    var token = new EmailVerificationToken();
    token.setId(10L);
    token.setTokenHash(SecureTokens.sha256Hex("t"));
    token.setPurpose(TokenPurpose.SIGN_UP);
    token.setUser(user);
    token.setCreatedAt(now().minusSeconds(60));
    token.setExpiresAt(expiresAt);
    token.setUsed(used);
    when(repo.findByTokenHashWithUser(SecureTokens.sha256Hex("t"))).thenReturn(Optional.of(token));
    when(repo.findById(10L)).thenReturn(Optional.of(token));
    when(users.findByIdForUpdate(1L)).thenReturn(Optional.of(user));
    when(repo.reservePasswordLookup(10L, VerificationService.MAX_PASSWORD_LOOKUPS)).thenAnswer(inv -> {
      if (token.getPasswordLookups() >= VerificationService.MAX_PASSWORD_LOOKUPS) {
        return 0;
      }
      token.setPasswordLookups(token.getPasswordLookups() + 1);
      return 1;
    });
    return token;
  }

  @Test
  void theLinkHolderChoosesThePasswordAndEverythingElseFollows() throws AuthException {
    var token = link(AccountStatus.PENDING, now().plusSeconds(600), false);
    var user = token.getUser();

    service.verify("t", " Alice@Example.com ", NEW_PASSWORD);

    assertThat(user.getAccountStatus()).isEqualTo(AccountStatus.ACTIVE);
    assertThat(encoder.matches(NEW_PASSWORD, user.getPasswordHash())).isTrue();
    assertThat(token.isUsed()).isTrue();
    verify(repo).voidOtherTokens(eq(user), eq(TokenPurpose.SIGN_UP), eq(10L), any());
    verify(refreshTokens).revokeAllByUserId(1L);
    verify(mails).accountActivated(EMAIL);
  }

  /** A leaked link alone is useless: the account's address must be entered too. */
  @Test
  void aWrongAddressIsRejectedAndCountedAndTheLinkDiesAfterFiveTries() {
    var token = link(AccountStatus.PENDING, now().plusSeconds(600), false);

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

  /** The local list alone decides: nothing is sent, nothing counted, the link stays usable. */
  @Test
  void aPasswordOnTheLocalListIsRefusedWithoutAskingAnyone() throws AuthException {
    var token = link(AccountStatus.PENDING, now().plusSeconds(600), false);

    assertThatThrownBy(() -> service.verify("t", " Alice@Example.com ", "passwordpassword"))
        .isInstanceOf(AuthException.class).hasMessage("PASSWORD_COMPROMISED");
    org.mockito.Mockito.verifyNoInteractions(pwned);
    assertThat(token.getPasswordLookups()).isZero();
    verify(encoder, never()).encode(any());

    service.verify("t", EMAIL, NEW_PASSWORD);
    assertThat(token.getUser().getAccountStatus()).isEqualTo(AccountStatus.ACTIVE);
  }

  /** One link cannot cause any number of outgoing requests; the last allowed one can still succeed. */
  @Test
  void aLinkMayAskAboutTenPasswords() throws AuthException {
    var token = link(AccountStatus.PENDING, now().plusSeconds(600), false);
    when(pwned.contains("a breached one, sadly")).thenReturn(true);
    for (int i = 1; i < VerificationService.MAX_PASSWORD_LOOKUPS; i++) {
      assertThatThrownBy(() -> service.verify("t", EMAIL, "a breached one, sadly")).hasMessage("PASSWORD_COMPROMISED");
    }
    assertThat(token.isUsed()).isFalse();
    service.check("t");

    service.verify("t", EMAIL, NEW_PASSWORD);

    assertThat(token.getUser().getAccountStatus()).isEqualTo(AccountStatus.ACTIVE);
  }

  /** A busy server (503) must not use up the link: ten retries would kill it. */
  @Test
  void aBusyServerUsesUpNothing() throws AuthException {
    var token = link(AccountStatus.PENDING, now().plusSeconds(600), false);
    org.mockito.Mockito.doThrow(new PasswordHashingBusyException()).when(encoder).encode(NEW_PASSWORD);
    for (int i = 0; i <= VerificationService.MAX_PASSWORD_LOOKUPS; i++) {
      assertThatThrownBy(() -> service.verify("t", EMAIL, NEW_PASSWORD)).isInstanceOf(PasswordHashingBusyException.class);
    }
    assertThat(token.getPasswordLookups()).isZero();
    org.mockito.Mockito.verifyNoInteractions(pwned);

    org.mockito.Mockito.doCallRealMethod().when(encoder).encode(NEW_PASSWORD);
    service.verify("t", EMAIL, NEW_PASSWORD);
    assertThat(token.getUser().getAccountStatus()).isEqualTo(AccountStatus.ACTIVE);
  }

  @Test
  void afterTenLookupsTheLinkIsDead() {
    var token = link(AccountStatus.PENDING, now().plusSeconds(600), false);
    token.setPasswordLookups(VerificationService.MAX_PASSWORD_LOOKUPS);

    assertThatThrownBy(() -> service.check("t")).hasMessage("INVALID_LINK");
    assertThatThrownBy(() -> service.verify("t", EMAIL, NEW_PASSWORD)).hasMessage("INVALID_LINK");
    org.mockito.Mockito.verifyNoInteractions(pwned);
  }

  /** Only the holder of a link who knows the address can make the server ask the breach database. */
  @Test
  void aWrongAddressAsksNothingAboutThePassword() {
    link(AccountStatus.PENDING, now().plusSeconds(600), false);

    assertThatThrownBy(() -> service.verify("t", "guess@example.com", NEW_PASSWORD)).hasMessage("INVALID_LINK_OR_EMAIL");
    org.mockito.Mockito.verifyNoInteractions(pwned);
  }

  /** The address is compared under the user-row lock, never against a stale read. */
  @Test
  void theAddressIsComparedUnderTheLock() throws AuthException {
    link(AccountStatus.PENDING, now().plusSeconds(600), false);

    service.verify("t", EMAIL, NEW_PASSWORD);

    verify(users, org.mockito.Mockito.times(3)).findByIdForUpdate(1L); // address check, lookup count, final step
  }

  /** No password is hashed for a request without a usable link or the right address. */
  @Test
  void nothingIsHashedWithoutAUsableLinkAndTheRightAddress() {
    link(AccountStatus.PENDING, now().plusSeconds(600), false);

    assertThatThrownBy(() -> service.verify("unknown", EMAIL, NEW_PASSWORD)).isInstanceOf(AuthException.class);
    assertThatThrownBy(() -> service.verify("t", "other@example.com", NEW_PASSWORD)).isInstanceOf(AuthException.class);

    verify(encoder, never()).encode(anyString());
  }

  @Test
  void anOlderLinkAfterConfirmationSaysAlreadyConfirmed() throws AuthException {
    var token = link(AccountStatus.PENDING, now().plusSeconds(600), false);
    service.verify("t", EMAIL, NEW_PASSWORD);

    assertThatThrownBy(() -> service.check("t")).isInstanceOf(AuthException.class).hasMessage("ALREADY_CONFIRMED");
    assertThatThrownBy(() -> service.verify("t", EMAIL, "another password"))
        .isInstanceOf(AuthException.class).hasMessage("ALREADY_CONFIRMED");
    assertThat(encoder.matches(NEW_PASSWORD, token.getUser().getPasswordHash())).isTrue();
  }

  @ParameterizedTest
  @EnumSource(value = AccountStatus.class, names = {"BLOCKED", "DELETED"})
  void doesNotChangeABlockedOrDeletedAccount(AccountStatus status) {
    var user = link(status, now().plusSeconds(600), false).getUser();

    assertThatThrownBy(() -> service.verify("t", EMAIL, NEW_PASSWORD))
        .isInstanceOf(AuthException.class).hasMessage("INVALID_LINK");
    assertThat(user.getAccountStatus()).isEqualTo(status);
    assertThat(user.getPasswordHash()).isNull();
  }

  @Test
  void expiredAndUnknownLinksAndOtherPurposes() {
    var token = link(AccountStatus.PENDING, now().minusSeconds(1), false);
    assertThatThrownBy(() -> service.check("t")).hasMessage("LINK_EXPIRED");
    assertThatThrownBy(() -> service.verify("t", EMAIL, NEW_PASSWORD)).hasMessage("LINK_EXPIRED");
    assertThatThrownBy(() -> service.check("unknown")).hasMessage("INVALID_LINK");

    token.setExpiresAt(now().plusSeconds(600));
    token.setPurpose(TokenPurpose.PASSWORD_RESET); // a reset link never confirms a sign-up
    assertThatThrownBy(() -> service.verify("t", EMAIL, NEW_PASSWORD)).hasMessage("INVALID_LINK");
    assertThat(token.getUser().getAccountStatus()).isEqualTo(AccountStatus.PENDING);
  }

  /** #244: closing public sign-up also stops the links it has already sent, but not invitations. */
  @Test
  void whilePublicSignUpIsClosedOnlyInvitationsWork() throws AuthException {
    var closed = service(PublicSignUp.CLOSED);
    var token = link(AccountStatus.PENDING, now().plusSeconds(600), false);
    assertThatThrownBy(() -> closed.check("t")).hasMessage("INVALID_LINK");
    assertThatThrownBy(() -> closed.verify("t", EMAIL, NEW_PASSWORD)).hasMessage("INVALID_LINK");
    assertThat(token.getUser().getAccountStatus()).isEqualTo(AccountStatus.PENDING);

    token.setPurpose(TokenPurpose.INVITATION);
    closed.check("t");
    closed.verify("t", EMAIL, NEW_PASSWORD);
    assertThat(token.getUser().getAccountStatus()).isEqualTo(AccountStatus.ACTIVE);
  }

  /** Whoever confirmed while sign-up was open is still told to sign in. */
  @Test
  void aUsedSignUpLinkSaysAlreadyConfirmedAlsoWhileClosed() {
    link(AccountStatus.ACTIVE, now().plusSeconds(600), true);

    assertThatThrownBy(() -> service(PublicSignUp.CLOSED).check("t")).hasMessage("ALREADY_CONFIRMED");
  }

  /** Re-checked under the lock: a second submission that passed the first check fails. */
  @Test
  void aSecondSubmissionLosesTheRace() {
    var token = link(AccountStatus.PENDING, now().plusSeconds(600), false);
    var pending = token.getUser();
    var confirmed = User.builder().id(1L).email(EMAIL).passwordHash("set by the other request").build();
    confirmed.setAccountStatus(AccountStatus.ACTIVE);
    var used = new EmailVerificationToken();
    used.setId(10L);
    used.setPurpose(TokenPurpose.SIGN_UP);
    used.setUser(confirmed);
    used.setUsed(true);
    used.setExpiresAt(token.getExpiresAt());
    // The address check still sees the pending state; the final locked step sees the other request's result.
    when(users.findByIdForUpdate(1L)).thenReturn(Optional.of(pending), Optional.of(confirmed));
    when(repo.findById(10L)).thenReturn(Optional.of(token), Optional.of(used));

    assertThatThrownBy(() -> service.verify("t", EMAIL, NEW_PASSWORD)).hasMessage("ALREADY_CONFIRMED");
    assertThat(confirmed.getPasswordHash()).isEqualTo("set by the other request");
    verify(mails, never()).accountActivated(anyString());
  }

  @Test
  void anIssuedLinkHoldsNoUsableTokenAndIsQueuedForSending() {
    var user = User.builder().id(1L).email(EMAIL).build();
    var saved = ArgumentCaptor.forClass(EmailVerificationToken.class);

    assertThat(service.issueLink(user)).isTrue();

    verify(repo).save(saved.capture());
    var stored = saved.getValue();
    assertThat(stored.getTokenHash()).hasSize(64); // digest of a random value nobody knows
    assertThat(stored.getPurpose()).isEqualTo(TokenPurpose.SIGN_UP);
    assertThat(stored.getExpiresAt()).isEqualTo(now().plus(VerificationService.TOKEN_LIFETIME));
    verify(mails).signUpLink(stored);
  }

  /** The invariant: a new link is refused only while live ones exist; no daily limit. */
  @Test
  @ExtendWith(OutputCaptureExtension.class)
  void aNewLinkIsRefusedOnlyWhileLiveOnesExist(CapturedOutput output) {
    var user = User.builder().id(1L).email(EMAIL).build();
    when(repo.countLive(eq(user), eq(TokenPurpose.SIGN_UP), any(), eq(VerificationService.MAX_FAILED_CHECKS),
        eq(VerificationService.MAX_PASSWORD_LOOKUPS)))
        .thenReturn((long) VerificationService.MAX_LIVE_LINKS);
    assertThat(service.issueLink(user)).isFalse();

    when(repo.countLive(eq(user), eq(TokenPurpose.SIGN_UP), any(), eq(VerificationService.MAX_FAILED_CHECKS),
        eq(VerificationService.MAX_PASSWORD_LOOKUPS)))
        .thenReturn(0L);
    assertThat(service.issueLink(user)).isTrue();

    assertThat(output.getAll()).contains("Sign-up link limit reached").contains("user id 1")
        .doesNotContain(EMAIL);
  }
}
