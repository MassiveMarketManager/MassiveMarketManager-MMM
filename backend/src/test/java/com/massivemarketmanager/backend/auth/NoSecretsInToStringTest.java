package com.massivemarketmanager.backend.auth;

import static org.assertj.core.api.Assertions.assertThat;

import com.massivemarketmanager.backend.user.User;
import com.massivemarketmanager.backend.user.UserRequestDto;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseCookie;

/** Records print their components by default; these hold secrets or personal data and can reach logs. */
class NoSecretsInToStringTest {

  private static final String EMAIL = "alice@example.com";
  private static final String SECRET = "s3cret-value";
  private static final AuthResponseDto TOKENS = new AuthResponseDto(SECRET, "Bearer", 900, 14_400, 3_600, null);

  @Test
  void requestAndResponseRecordsPrintNoValues() {
    assertThat(String.join("|",
        new SignInRequestDto(EMAIL, SECRET).toString(),
        new SignUpRequestDto(EMAIL).toString(),
        new VerifyRequest(SECRET, EMAIL, SECRET).toString(),
        new VerifyCheckRequest(SECRET).toString(),
        TOKENS.toString(),
        new AuthService.SignIn(TOKENS, SessionCookies.of(SECRET, SECRET, Duration.ofHours(1)),
            ResponseCookie.from("device", SECRET).build(), 1, 2).toString(),
        new AuthService.Refresh(TOKENS, SessionCookies.of(SECRET, SECRET, Duration.ofHours(1))).toString(),
        new RefreshTokenSigner.Genuine(1, 2, SECRET).toString(),
        new TokenService.AccessToken(SECRET, Instant.now()).toString(),
        new TokenService.Tokens(new TokenService.AccessToken(SECRET, Instant.now()), SECRET, Instant.now(),
            Duration.ofHours(1), User.builder().email(EMAIL).build(), 1).toString(),
        new UserRequestDto(EMAIL, SECRET).toString(),
        new AuthMailWorker.Claimed(1L, AuthMail.Kind.SIGN_UP_LINK, EMAIL, 2L, UUID.randomUUID()).toString()))
        .doesNotContain(EMAIL, SECRET);
  }
}
