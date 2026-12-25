package com.massivemarketmanager.backend.auth;

import com.massivemarketmanager.backend.config.Secrets;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtParser;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.UnsupportedJwtException;
import io.jsonwebtoken.security.Keys;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Clock;
import java.time.Instant;
import java.util.Date;
import java.util.Optional;
import java.util.UUID;
import javax.crypto.SecretKey;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;

/**
 * Issues and checks access tokens. Knows no repository on purpose: RequestLimitFilter checks the token
 * before it counts the request, to know which limit pays (at the auth endpoints except /api/auth/me an
 * access token plays no part). So a check costs little: it reads at most {@link #MAX_LENGTH}
 * characters and computes at most one HMAC. Only the database knows whether the session is live;
 * JwtTokenFilter asks it, once the request was counted.
 */
@Component
public class AccessTokens {

  /** Marks a JWT as an access token of this API, so a token signed for another purpose is refused. */
  static final String AUDIENCE = "mmm-api";

  /** Ours have about 250 characters. Longer ones are refused before anything is decoded or computed. */
  static final int MAX_LENGTH = 1024;

  /** The claim with the id of the session. */
  static final String SESSION = "sid";

  private static final String BEARER_PREFIX = "Bearer ";

  private final SecretKey key;
  private final String issuer;
  private final long ttlSeconds;
  private final Clock clock;
  private final JwtParser parser;

  /** Whom an access token was issued to, and for which session. */
  public record Subject(long userId, long sessionId) {
  }

  /** Checks the secret at startup, before any request is served, instead of on the first token. */
  public AccessTokens(@Value("${security.jwt.secret}") String secret, // JWT_SECRET: base64url, at least 32 bytes
      @Value("${security.jwt.issuer:mmm}") String issuer,
      @Value("${security.jwt.access-ttl-seconds:900}") long ttlSeconds, Clock clock) {
    this.key = Keys.hmacShaKeyFor(Secrets.decodeAtLeast("JWT_SECRET", secret, 32));
    this.issuer = issuer;
    this.ttlSeconds = ttlSeconds;
    this.clock = clock;
    this.parser = Jwts.parser()
        .clock(() -> Date.from(clock.instant()))
        // Only HS256: the key is long enough for HS384/HS512 too, and jjwt would accept any of them.
        .sig().clear().add(Jwts.SIG.HS256).and()
        // No compressed tokens: we issue none, and a small one could unpack to a very large one.
        .zip().clear().and()
        .verifyWith(key)
        .requireIssuer(issuer)
        .requireAudience(AUDIENCE)
        .build();
  }

  /** @param sessionEnd when the session ends without further activity; the token never lives longer */
  public TokenService.AccessToken create(long userId, long sessionId, Instant sessionEnd) {
    Instant now = clock.instant();
    Instant full = now.plusSeconds(ttlSeconds);
    Instant exp = full.isBefore(sessionEnd) ? full : sessionEnd;

    String token = Jwts.builder()
        .id(UUID.randomUUID().toString())
        .issuer(issuer)
        .audience().add(AUDIENCE).and()
        .subject(String.valueOf(userId))
        .claim(SESSION, String.valueOf(sessionId))
        .issuedAt(Date.from(now))
        .expiration(Date.from(exp))
        // No e-mail or role: the token is readable by anyone who holds it, and the server takes
        // the role from the database on every request (JwtTokenFilter).
        .signWith(key, Jwts.SIG.HS256)
        .compact();

    return new TokenService.AccessToken(token, exp);
  }

  /**
   * User and session of the request's access token, see {@link #subject}. The one place that reads the
   * header: the limit must count for the same account the request is then served for.
   */
  public Optional<Subject> subjectOf(HttpServletRequest request) {
    String header = request.getHeader(HttpHeaders.AUTHORIZATION);
    return header == null || !header.startsWith(BEARER_PREFIX)
        ? Optional.empty()
        : subject(header.substring(BEARER_PREFIX.length()));
  }

  public Optional<Long> userIdOf(HttpServletRequest request) {
    return subjectOf(request).map(Subject::userId);
  }

  /**
   * Validates an access token once (signature, expiry, issuer, audience) and returns whom it was issued
   * to; empty for any invalid, expired or malformed token and for one without a session. Never throws
   * for bad input. Whether the session is still live, only the database knows (JwtTokenFilter).
   */
  Optional<Subject> subject(String token) {
    if (token.length() > MAX_LENGTH) {
      return Optional.empty();
    }
    try {
      Claims claims = parse(token);
      return Optional.of(new Subject(Long.parseLong(claims.getSubject()),
          Long.parseLong(claims.get(SESSION, String.class))));
    } catch (RuntimeException e) { // so wide: jjwt throws undocumented types for untrusted input, before any limit counts
      return Optional.empty();
    }
  }

  /** A token without an expiry is rejected (jjwt alone would treat it as never expiring). */
  private Claims parse(String token) {
    Claims claims = parser.parseSignedClaims(token).getPayload();
    if (claims.getExpiration() == null) {
      throw new UnsupportedJwtException("Access tokens must have an expiry");
    }
    return claims;
  }
}
