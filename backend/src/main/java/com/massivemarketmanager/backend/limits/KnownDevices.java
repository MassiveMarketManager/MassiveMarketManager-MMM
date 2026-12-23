package com.massivemarketmanager.backend.limits;

import com.massivemarketmanager.backend.config.Secrets;
import com.massivemarketmanager.backend.user.User;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Remembers in a cookie that this browser signed in to an account before (OWASP "device cookies").
 * It is no credential: without the password it only gives attempts that others cannot use up.
 *
 * <p>The value is random text, the time and a MAC over both, the account and its password hash. So it
 * cannot be made up or used for another account, and changing the password ends it everywhere.
 */
@Component
public class KnownDevices {

  public static final String COOKIE = "mmm_device";
  public static final Duration LIFETIME = Duration.ofDays(180);
  private static final int NONCE_BYTES = 16;
  private static final int MAC_BYTES = 32;
  private static final int LENGTH = NONCE_BYTES + Long.BYTES + MAC_BYTES;

  private final SecretKeySpec key;
  private final Clock clock;
  private final SecureRandom random = new SecureRandom();

  /** A key of its own, derived from the JWT secret: a MAC made here is worthless as a token and vice versa. */
  public KnownDevices(@Value("${security.jwt.secret}") String jwtSecret, Clock clock) {
    this.key = new SecretKeySpec(
        mac(new SecretKeySpec(Secrets.decodeAtLeast("JWT_SECRET", jwtSecret, 32), "HmacSHA256"),
            "mmm device cookie v1".getBytes(StandardCharsets.UTF_8)), "HmacSHA256");
    this.clock = clock;
  }

  public String issue(User user) {
    byte[] nonce = new byte[NONCE_BYTES];
    random.nextBytes(nonce);
    var head = ByteBuffer.allocate(NONCE_BYTES + Long.BYTES).put(nonce).putLong(clock.instant().getEpochSecond()).array();
    var value = ByteBuffer.allocate(LENGTH).put(head).put(mac(head, user)).array();
    return Base64.getUrlEncoder().withoutPadding().encodeToString(value);
  }

  /** Whether the cookie was issued for exactly this account and its present password. */
  public boolean isKnown(String cookie, User user) {
    if (cookie == null || user.getPasswordHash() == null || cookie.length() > 2 * LENGTH) {
      return false;
    }
    byte[] value;
    try {
      value = Base64.getUrlDecoder().decode(cookie);
    } catch (IllegalArgumentException _) {
      return false;
    }
    if (value.length != LENGTH) {
      return false;
    }
    var buffer = ByteBuffer.wrap(value);
    byte[] head = new byte[NONCE_BYTES + Long.BYTES];
    buffer.get(head);
    byte[] given = new byte[MAC_BYTES];
    buffer.get(given);
    if (!MessageDigest.isEqual(given, mac(head, user))) {
      return false;
    }
    Instant issued = Instant.ofEpochSecond(ByteBuffer.wrap(head, NONCE_BYTES, Long.BYTES).getLong());
    return issued.plus(LIFETIME).isAfter(clock.instant());
  }

  private byte[] mac(byte[] head, User user) {
    byte[] account = (user.getId() + "\n" + user.getPasswordHash()).getBytes(StandardCharsets.UTF_8);
    return mac(key, ByteBuffer.allocate(head.length + account.length).put(head).put(account).array());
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
