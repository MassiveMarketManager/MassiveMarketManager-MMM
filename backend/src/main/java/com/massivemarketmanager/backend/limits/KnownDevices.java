package com.massivemarketmanager.backend.limits;

import com.massivemarketmanager.backend.config.Secrets;
import com.massivemarketmanager.backend.user.User;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseCookie;
import org.springframework.stereotype.Component;

/**
 * Remembers in a cookie that this browser signed in to an account before (OWASP "device cookies").
 * It is no credential: without the password it only gives a few attempts that others cannot use up
 * ({@link Limiter#tryTakeDevice}).
 *
 * <p>The cookie holds the account id, a random part, the time, short MACs of the e-mail address and of
 * the password hash, and a MAC over everything. So whether it is genuine, and for which address, is
 * known before any limit is counted and without the database. It cannot be made up or used for
 * another account, and a changed password ends the exemption everywhere. (A cookie from before the change still
 * counts for the devices' shared limit, but one cookie can take only a part of it: LimitProps.)
 */
@Component
public class KnownDevices {

  public static final String COOKIE = "mmm_device";
  static final Duration LIFETIME = Duration.ofDays(180);
  private static final int NONCE_BYTES = 16;
  private static final int TAG_BYTES = 16;
  private static final int MAC_BYTES = 32;
  private static final int SIGNED_BYTES = Long.BYTES + NONCE_BYTES + Long.BYTES + 2 * TAG_BYTES;

  private final SecretKeySpec key;
  private final Clock clock;
  private final SecureRandom random = new SecureRandom();

  /**
   * A genuine cookie; says nothing yet about whom the request is for.
   *
   * @param id the random part: tells this cookie from all others of the account. Never log it
   */
  public record Device(long accountId, String id, byte[] emailTag, byte[] passwordTag) {
    @Override
    public String toString() {
      return "Device[<redacted>]";
    }
  }

  /** A key of its own, derived from the JWT secret: a MAC made here is worthless as a token and vice versa. */
  public KnownDevices(@Value("${security.jwt.secret}") String jwtSecret, Clock clock) {
    this.key = new SecretKeySpec(
        mac(new SecretKeySpec(Secrets.decodeAtLeast("JWT_SECRET", jwtSecret, 32), "HmacSHA256"),
            "mmm device cookie v1".getBytes(StandardCharsets.UTF_8)), "HmacSHA256");
    this.clock = clock;
  }

  /** Sent back only to sign-in, unreadable for scripts, never sent from other sites. */
  public ResponseCookie cookie(User user) {
    return ResponseCookie.from(COOKIE, issue(user))
        .httpOnly(true).secure(true).sameSite("Strict").path("/api/auth/sign-in").maxAge(LIFETIME).build();
  }

  String issue(User user) {
    byte[] nonce = new byte[NONCE_BYTES];
    random.nextBytes(nonce);
    byte[] signed = ByteBuffer.allocate(SIGNED_BYTES).putLong(user.getId()).put(nonce)
        .putLong(clock.instant().getEpochSecond()).put(emailTag(user.getEmail())).put(passwordTag(user.getPasswordHash())).array();
    return Base64.getUrlEncoder().withoutPadding()
        .encodeToString(ByteBuffer.allocate(SIGNED_BYTES + MAC_BYTES).put(signed).put(mac("cookie", signed)).array());
  }

  Device read(HttpServletRequest request) {
    Cookie[] cookies = request.getCookies();
    if (cookies == null) {
      return null;
    }
    return Arrays.stream(cookies).filter(c -> c.getName().equals(COOKIE)).findFirst().map(c -> read(c.getValue())).orElse(null);
  }

  /** Null unless we issued exactly this value and it has not expired. */
  public Device read(String cookie) {
    if (cookie == null || cookie.length() > 2 * (SIGNED_BYTES + MAC_BYTES)) {
      return null;
    }
    byte[] value;
    try {
      value = Base64.getUrlDecoder().decode(cookie);
    } catch (IllegalArgumentException _) {
      return null;
    }
    if (value.length != SIGNED_BYTES + MAC_BYTES) {
      return null;
    }
    byte[] signed = Arrays.copyOf(value, SIGNED_BYTES);
    if (!MessageDigest.isEqual(Arrays.copyOfRange(value, SIGNED_BYTES, value.length), mac("cookie", signed))) {
      return null;
    }
    var fields = ByteBuffer.wrap(signed);
    long accountId = fields.getLong();
    byte[] nonce = new byte[NONCE_BYTES];
    fields.get(nonce);
    Instant issued = Instant.ofEpochSecond(fields.getLong());
    byte[] emailTag = new byte[TAG_BYTES];
    byte[] passwordTag = new byte[TAG_BYTES];
    fields.get(emailTag).get(passwordTag);
    return issued.plus(LIFETIME).isAfter(clock.instant())
        ? new Device(accountId, HexFormat.of().formatHex(nonce), emailTag, passwordTag) : null;
  }

  /** Whether the device signed in with this (normalised) address before. Needs no database. */
  public boolean isFor(Device device, String email) {
    return device != null && MessageDigest.isEqual(device.emailTag(), emailTag(email));
  }

  /** Whether the password is still the one the device signed in with. */
  public boolean isCurrent(Device device, User user) {
    return user.getPasswordHash() != null && device.accountId() == user.getId()
        && MessageDigest.isEqual(device.passwordTag(), passwordTag(user.getPasswordHash()));
  }

  private byte[] emailTag(String email) {
    return Arrays.copyOf(mac("email", email.getBytes(StandardCharsets.UTF_8)), TAG_BYTES);
  }

  private byte[] passwordTag(String passwordHash) {
    return Arrays.copyOf(mac("password", passwordHash.getBytes(StandardCharsets.UTF_8)), TAG_BYTES);
  }

  /** @param use keeps the three kinds of MAC apart */
  private byte[] mac(String use, byte[] data) {
    return mac(key, (use + '\n').getBytes(StandardCharsets.US_ASCII), data);
  }

  private static byte[] mac(SecretKeySpec key, byte[]... parts) {
    try {
      Mac mac = Mac.getInstance("HmacSHA256");
      mac.init(key);
      for (byte[] part : parts) {
        mac.update(part);
      }
      return mac.doFinal();
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException(e);
    }
  }
}
