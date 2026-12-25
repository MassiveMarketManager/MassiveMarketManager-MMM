package com.massivemarketmanager.backend.auth;

import static org.assertj.core.api.Assertions.assertThat;

import com.massivemarketmanager.backend.user.User;
import com.massivemarketmanager.backend.user.UserRequestDto;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Records print their components by default; these hold secrets or personal data and can reach logs. */
class NoSecretsInToStringTest {

  private static final String EMAIL = "alice@example.com";
  private static final String SECRET = "s3cret-value";

  @Test
  void requestAndResponseRecordsPrintNoValues() {
    assertThat(String.join("|",
        new SignInRequestDto(EMAIL, SECRET).toString(),
        new SignUpRequestDto(EMAIL).toString(),
        new VerifyRequest(SECRET, EMAIL, SECRET).toString(),
        new VerifyCheckRequest(SECRET).toString(),
        new RefreshRequestDto(SECRET).toString(),
        new AuthResponseDto(SECRET, SECRET, "Bearer", 900, null).toString(),
        new TokenService.AccessToken(SECRET, Instant.now()).toString(),
        new TokenService.Tokens(new TokenService.AccessToken(SECRET, Instant.now()), SECRET,
            User.builder().email(EMAIL).build()).toString(),
        new UserRequestDto(EMAIL, SECRET).toString(),
        new AuthMailWorker.Claimed(1L, AuthMail.Kind.SIGN_UP_LINK, EMAIL, 2L, UUID.randomUUID()).toString()))
        .doesNotContain(EMAIL, SECRET);
  }
}
