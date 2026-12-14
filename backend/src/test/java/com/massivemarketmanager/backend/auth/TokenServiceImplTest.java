package com.massivemarketmanager.backend.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.massivemarketmanager.backend.config.InvalidSecretException;
import com.massivemarketmanager.backend.user.User;
import java.security.SecureRandom;
import java.util.Base64;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

class TokenServiceImplTest {

  private static TokenServiceImpl serviceWithSecret(String secret) {
    var service = new TokenServiceImpl(null);
    ReflectionTestUtils.setField(service, "jwtSecretB64", secret);
    ReflectionTestUtils.setField(service, "issuer", "mmm");
    ReflectionTestUtils.setField(service, "accessTtlSec", 900L);
    return service;
  }

  private static String randomBase64Url(int bytes) {
    byte[] b = new byte[bytes];
    new SecureRandom().nextBytes(b);
    return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
  }

  @Test
  void initFailsForAShortSecret() {
    var service = serviceWithSecret(randomBase64Url(16));

    assertThatThrownBy(service::init)
        .isInstanceOf(InvalidSecretException.class)
        .hasMessage("JWT_SECRET must decode to at least 32 bytes, but has 16");
  }

  @Test
  void initFailsForAMissingOrMalformedSecret() {
    assertThatThrownBy(serviceWithSecret("")::init).isInstanceOf(InvalidSecretException.class);
    assertThatThrownBy(serviceWithSecret("root")::init).isInstanceOf(InvalidSecretException.class);
    assertThatThrownBy(serviceWithSecret("%%%%")::init).isInstanceOf(InvalidSecretException.class);
  }

  @Test
  void tokensSignedWithAValidSecretVerify() {
    var service = serviceWithSecret(randomBase64Url(48));
    service.init();
    User user = User.builder().id(42L).email("alice@example.com").passwordHash("hash").build();

    String token = service.createAccessToken(user).token();

    assertThat(service.validateAccessToken(token)).isTrue();
    assertThat(service.getUserIdFromAccess(token)).isEqualTo(42L);
  }

  @Test
  void tokensSignedWithAnotherSecretAreRejected() {
    var signer = serviceWithSecret(randomBase64Url(48));
    signer.init();
    var verifier = serviceWithSecret(randomBase64Url(48));
    verifier.init();
    User user = User.builder().id(1L).email("bob@example.com").passwordHash("hash").build();

    assertThat(verifier.validateAccessToken(signer.createAccessToken(user).token())).isFalse();
  }
}
