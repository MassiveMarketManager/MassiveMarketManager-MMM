// TokenServiceImpl.java
package com.massivemarketmanager.backend.auth;

import com.massivemarketmanager.backend.config.Secrets;
import com.massivemarketmanager.backend.user.User;
import io.jsonwebtoken.*;
import io.jsonwebtoken.security.Keys;
import jakarta.annotation.PostConstruct;
import jakarta.transaction.Transactional;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class TokenServiceImpl implements TokenService {

  /** Marks a JWT as an access token of this API, so a token signed for another purpose is refused. */
  static final String ACCESS_AUDIENCE = "mmm-api";

  private final RefreshTokenRepository refreshRepo;

  @Value("${security.jwt.secret}")          // JWT_SECRET: base64url, at least 32 bytes
  private String jwtSecretB64;
  private SecretKey signingKey;
  @Value("${security.jwt.issuer:mmm}")
  private String issuer;
  @Value("${security.jwt.access-ttl-seconds:900}") // 15 мин
  private long accessTtlSec;
  @Value("${security.jwt.refresh-ttl-days:30}")    // 30 дней
  private long refreshTtlDays;

  /** Checks the secret at startup, before any request is served, instead of on the first token. */
  @PostConstruct
  void init() {
    signingKey = Keys.hmacShaKeyFor(Secrets.decodeAtLeast("JWT_SECRET", jwtSecretB64, 32));
    jwtSecretB64 = null; // only the key is needed from here on
  }

  private SecretKey key() {
    return signingKey;
  }

  @Override
  public AccessToken createAccessToken(User user) {
    Instant now = Instant.now();
    Instant exp = now.plusSeconds(accessTtlSec);

    String token = Jwts.builder()
        .id(UUID.randomUUID().toString())
        .issuer(issuer)
        .audience().add(ACCESS_AUDIENCE).and()
        .subject(String.valueOf(user.getId()))
        .issuedAt(java.util.Date.from(now))
        .expiration(java.util.Date.from(exp))
        // No e-mail or role: the token is readable by anyone who holds it, and the server takes
        // both from the database on every request (JwtTokenFilter).
        .signWith(key(), Jwts.SIG.HS256)
        .compact();

    return new AccessToken(token, exp);
  }

  @Override
  @Transactional
  public RefreshTokenView rotateRefreshToken(User user) {
    refreshRepo.revokeAllByUserId(user.getId());

    Instant now = Instant.now();
    Instant exp = now.plus(Duration.ofDays(refreshTtlDays));

    String plain = generateSecureToken();                // плейн уходит клиенту
    String hash  = sha256Hex(plain);                     // в БД кладём ХЭШ

    RefreshToken rt = RefreshToken.builder()
        .user(user)
        .tokenHash(hash)
        .expiresAt(exp)
        .createdAt(now)
        .revoked(false)
        .build();

    refreshRepo.save(rt);
    return new RefreshTokenView(plain, exp);
  }

  @Override
  public boolean validateAccessToken(String token) {
    return userIdFromAccessToken(token).isPresent();
  }

  @Override
  public Optional<Long> userIdFromAccessToken(String token) {
    try {
      return Optional.of(Long.parseLong(parse(token).getSubject()));
    } catch (JwtException | IllegalArgumentException e) { // incl. NumberFormatException
      return Optional.empty();
    }
  }

  /**
   * Verifies signature, expiry, issuer and audience. Only HS256 is accepted: the key is long
   * enough for HS384/HS512 too, and jjwt would otherwise accept any of them. A token without an
   * expiry is rejected (jjwt alone would treat it as never expiring).
   */
  private Claims parse(String token) {
    Claims claims = Jwts.parser()
        .sig().clear().add(Jwts.SIG.HS256).and()
        .verifyWith(key())
        .requireIssuer(issuer)
        .requireAudience(ACCESS_AUDIENCE)
        .build()
        .parseSignedClaims(token)
        .getPayload();
    if (claims.getExpiration() == null) {
      throw new UnsupportedJwtException("Access tokens must have an expiry");
    }
    return claims;
  }

  @Override
  public Optional<RefreshToken> resolveRefreshToken(String plainToken) {
    if (plainToken == null || plainToken.isBlank()) {
      return Optional.empty();
    }
    return refreshRepo.findByTokenHashWithUser(sha256Hex(plainToken))
        .filter(rt -> !rt.isRevoked())
        .filter(rt -> rt.getExpiresAt().isAfter(Instant.now()));
  }

  @Override
  @Transactional
  public void revokeAllRefreshTokens(Long userId) {
    refreshRepo.revokeAllByUserId(userId);
  }

  private static String generateSecureToken() {
    byte[] buf = new byte[32]; // 256 бит
    new SecureRandom().nextBytes(buf);
    return Base64.getUrlEncoder().withoutPadding().encodeToString(buf);
  }

  /**
   * Refresh tokens are 256-bit random values, so a plain digest is enough here —
   * there is no low-entropy secret to brute force. Unlike BCrypt it is
   * deterministic, which is what makes looking a token up by its hash possible.
   */
  private static String sha256Hex(String value) {
    try {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is not available", e);
    }
  }
}
