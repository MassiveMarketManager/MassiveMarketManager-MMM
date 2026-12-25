package com.massivemarketmanager.backend.auth;

import com.massivemarketmanager.backend.config.Secrets;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Issues refresh tokens and recognises the ones it has issued: session, user, end of the session, a
 * random part and a MAC over all of it. Knows no repository on purpose: RequestLimitFilter reads the
 * token to decide which limit a request counts for.
 *
 * <p>Genuine does not mean valid. Whether the token was exchanged or its session has ended, only the
 * database knows (TokenServiceImpl).
 */
@Component
public class RefreshTokenSigner {

  private static final int RANDOM_BYTES = 32;
  private static final int MAC_BYTES = 32;
  private static final int SIGNED_BYTES = 3 * Long.BYTES + RANDOM_BYTES;

  /** Characters of every token: base64url without padding. */
  static final int LENGTH = (4 * (SIGNED_BYTES + MAC_BYTES) + 2) / 3;

  private final SecretKeySpec key;
  private final Clock clock;
  private final SecureRandom random = new SecureRandom();

  /** A token we have issued, for a session whose maximum lifetime is not over. */
  public record Genuine(long sessionId, long userId, String token) {
    /** Never prints the token. */
    @Override
    public String toString() {
      return "Genuine[<redacted>]";
    }
  }

  /** A key of its own, derived from the JWT secret: a MAC made here is worthless elsewhere and vice versa. */
  public RefreshTokenSigner(@Value("${security.jwt.secret}") String jwtSecret, Clock clock) {
    this.key = new SecretKeySpec(
        mac(new SecretKeySpec(Secrets.decodeAtLeast("JWT_SECRET", jwtSecret, 32), "HmacSHA256"),
            "mmm refresh token v1".getBytes(StandardCharsets.UTF_8)), "HmacSHA256");
    this.clock = clock;
  }

  /** @param sessionEnd the end of the maximum lifetime, not of this token */
  public String issue(long sessionId, long userId, Instant sessionEnd) {
    byte[] randomPart = new byte[RANDOM_BYTES];
    random.nextBytes(randomPart);
    byte[] signed = ByteBuffer.allocate(SIGNED_BYTES).putLong(sessionId).putLong(userId)
        .putLong(sessionEnd.toEpochMilli()).put(randomPart).array();
    return encode(ByteBuffer.allocate(SIGNED_BYTES + MAC_BYTES).put(signed).put(mac(key, signed)).array());
  }

  /** The genuine token in the cookie of the request; empty also if there are two cookies. Never throws. */
  public Optional<Genuine> read(HttpServletRequest request) {
    return read(SessionCookies.valueOf(request, SessionCookies.REFRESH));
  }

  /**
   * Every genuine token in the cookies of the request, each one once. For signing out. Never throws. Only
   * the size of the request header (Tomcat: 8 KB) bounds their number, and each one costs database queries.
   */
  List<Genuine> readAll(HttpServletRequest request) {
    return SessionCookies.valuesOf(request, SessionCookies.REFRESH).stream()
        .flatMap(token -> read(token).stream()).distinct().toList();
  }

  Optional<Genuine> read(String token) {
    if (token == null || token.length() != LENGTH) {
      return Optional.empty();
    }
    byte[] value;
    try {
      value = Base64.getUrlDecoder().decode(token);
    } catch (IllegalArgumentException _) {
      return Optional.empty();
    }
    // The last character has four unused bits, which the decoder ignores. Only our own spelling counts:
    // another one of the same bytes would be genuine here and unknown to the database.
    if (value.length != SIGNED_BYTES + MAC_BYTES || !encode(value).equals(token)) {
      return Optional.empty();
    }
    byte[] signed = Arrays.copyOf(value, SIGNED_BYTES);
    if (!MessageDigest.isEqual(Arrays.copyOfRange(value, SIGNED_BYTES, value.length), mac(key, signed))) {
      return Optional.empty();
    }
    var fields = ByteBuffer.wrap(signed);
    var genuine = new Genuine(fields.getLong(), fields.getLong(), token);
    return Instant.ofEpochMilli(fields.getLong()).isAfter(clock.instant()) ? Optional.of(genuine) : Optional.empty();
  }

  private static String encode(byte[] value) {
    return Base64.getUrlEncoder().withoutPadding().encodeToString(value);
  }

  private static byte[] mac(SecretKeySpec key, byte[] data) {
    try {
      Mac mac = Mac.getInstance("HmacSHA256");
      mac.init(key);
      return mac.doFinal(data);
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException(e);
    }
  }
}
