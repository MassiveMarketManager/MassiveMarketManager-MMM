package com.massivemarketmanager.backend.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.massivemarketmanager.backend.config.InvalidSecretException;
import com.massivemarketmanager.backend.user.User;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import javax.crypto.SecretKey;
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
    assertThat(service.userIdFromAccessToken(token)).contains(42L);

    // The payload is readable by anyone holding the token: no e-mail address, no role.
    String payload = new String(Base64.getUrlDecoder().decode(token.split("\\.")[1]),
        java.nio.charset.StandardCharsets.UTF_8);
    assertThat(payload).doesNotContain("alice@example.com", "\"email\"", "\"role\"");
  }

  @Test
  void onlyHs256AccessTokensOfThisApiAreAccepted() {
    String secret = randomBase64Url(64); // long enough for HS256, HS384 and HS512
    var service = serviceWithSecret(secret);
    service.init();
    SecretKey key = Keys.hmacShaKeyFor(Base64.getUrlDecoder().decode(secret));
    Date inAMinute = Date.from(Instant.now().plusSeconds(60));

    String valid = base(key).compact();
    assertThat(service.validateAccessToken(valid)).isTrue();
    assertThat(service.userIdFromAccessToken(valid)).contains(7L);

    var rejected = java.util.Map.of(
        "HS384", base(key).signWith(key, Jwts.SIG.HS384).compact(),
        "HS512", base(key).signWith(key, Jwts.SIG.HS512).compact(),
        "other issuer", base(key).issuer("someone-else").compact(),
        "no issuer", base(key).issuer(null).compact(),
        "other audience", base(key).audience().single("another-service").compact(),
        "no expiry", base(key).expiration(null).compact(),
        "expired", base(key).expiration(Date.from(Instant.now().minusSeconds(1))).compact(),
        "unsigned", Jwts.builder().subject("7").issuer("mmm").audience().add("mmm-api").and()
            .expiration(inAMinute).compact(),
        "non-numeric subject", base(key).subject("admin").compact(),
        "garbage", "not.a.jwt");
    rejected.forEach((label, token) -> {
      assertThat(service.validateAccessToken(token)).as(label).isFalse();
      assertThat(service.userIdFromAccessToken(token)).as(label).isEmpty();
    });
    assertThat(service.validateAccessToken(
        Jwts.builder().subject("7").issuer("mmm").expiration(inAMinute)
            .signWith(key, Jwts.SIG.HS256).compact())).as("no audience").isFalse();
  }

  /** A valid access token for {@code key}; tests change one property at a time. */
  private static io.jsonwebtoken.JwtBuilder base(SecretKey key) {
    return Jwts.builder().subject("7").issuer("mmm").audience().add("mmm-api").and()
        .expiration(Date.from(Instant.now().plusSeconds(60)))
        .signWith(key, Jwts.SIG.HS256);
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
