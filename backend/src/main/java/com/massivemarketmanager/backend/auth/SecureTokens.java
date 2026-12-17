package com.massivemarketmanager.backend.auth;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;

/** Random tokens that are sent to clients, and the digests under which they are stored. */
final class SecureTokens {

  private static final SecureRandom RANDOM = new SecureRandom();

  private SecureTokens() {
  }

  /** 256 random bits, base64url without padding (43 characters). */
  static String generate() {
    byte[] buf = new byte[32];
    RANDOM.nextBytes(buf);
    return Base64.getUrlEncoder().withoutPadding().encodeToString(buf);
  }

  /**
   * The tokens are 256-bit random values, so a plain digest is enough: there is no low-entropy
   * secret to brute force. Unlike a password hash it is deterministic, which is what makes looking
   * a token up by its digest possible.
   */
  static String sha256Hex(String value) {
    try {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is not available", e);
    }
  }
}
