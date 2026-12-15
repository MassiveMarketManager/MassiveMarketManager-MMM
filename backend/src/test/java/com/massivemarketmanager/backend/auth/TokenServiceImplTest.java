package com.massivemarketmanager.backend.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.massivemarketmanager.backend.config.InvalidSecretException;
import com.massivemarketmanager.backend.user.User;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import io.jsonwebtoken.security.MacAlgorithm;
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
    assertThat(service.getUserIdFromAccess(token)).isEqualTo(42L);
  }

  @Test
  void onlyHs256TokensWithTheConfiguredIssuerAreAccepted() {
    String secret = randomBase64Url(64); // long enough for HS256, HS384 and HS512
    var service = serviceWithSecret(secret);
    service.init();
    SecretKey key = Keys.hmacShaKeyFor(Base64.getUrlDecoder().decode(secret));
    Instant now = Instant.now();

    String hs256 = token(key, Jwts.SIG.HS256, "mmm", now.plusSeconds(60));
    String hs384 = token(key, Jwts.SIG.HS384, "mmm", now.plusSeconds(60));
    String hs512 = token(key, Jwts.SIG.HS512, "mmm", now.plusSeconds(60));
    String otherIssuer = token(key, Jwts.SIG.HS256, "someone-else", now.plusSeconds(60));
    String noIssuer = Jwts.builder().subject("7").expiration(Date.from(now.plusSeconds(60)))
        .signWith(key, Jwts.SIG.HS256).compact();
    String expired = token(key, Jwts.SIG.HS256, "mmm", now.minusSeconds(1));
    String unsigned = Jwts.builder().subject("7").issuer("mmm")
        .expiration(Date.from(now.plusSeconds(60))).compact();

    assertThat(service.validateAccessToken(hs256)).isTrue();
    assertThat(service.validateAccessToken(hs384)).isFalse();
    assertThat(service.validateAccessToken(hs512)).isFalse();
    assertThat(service.validateAccessToken(otherIssuer)).isFalse();
    assertThat(service.validateAccessToken(noIssuer)).isFalse();
    assertThat(service.validateAccessToken(expired)).isFalse();
    assertThat(service.validateAccessToken(unsigned)).isFalse();
    assertThat(service.validateAccessToken("not.a.jwt")).isFalse();
  }

  private static String token(SecretKey key, MacAlgorithm alg, String issuer, Instant expiresAt) {
    return Jwts.builder().subject("7").issuer(issuer).expiration(Date.from(expiresAt))
        .signWith(key, alg).compact();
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
