package com.massivemarketmanager.backend.auth;

import static org.assertj.core.api.Assertions.assertThat;

import com.massivemarketmanager.backend.user.User;
import org.junit.jupiter.api.Test;

/** What makes an access token valid is tested in AccessTokensTest. */
class TokenServiceImplTest {

  @Test
  void theAccessTokenIsTheUsers() {
    var accessTokens = new AccessTokens("dGhlIHNlY3JldCBvZiB0aGUgdGVzdHMsIDMyIGJ5dGVzIQ==", "mmm", 900);
    var service = new TokenServiceImpl(null, accessTokens);

    String token = service.createAccessToken(User.builder().id(42L).build()).token();

    assertThat(accessTokens.userId(token)).contains(42L);
  }
}
