package com.massivemarketmanager.backend.config;

import java.util.Base64;
import java.util.regex.Pattern;

/**
 * Decodes and checks secrets that come from the environment or Vault.
 *
 * <p>Error messages name the variable and the rule that failed, never the value or any part of
 * it. That is why decoding errors of {@link Base64} are not passed on: their message contains the
 * offending character.
 */
public final class Secrets {

  private static final Pattern BASE64 = Pattern.compile("[A-Za-z0-9+/]+={0,2}");
  private static final Pattern BASE64_URL = Pattern.compile("[A-Za-z0-9_-]+={0,2}");

  private Secrets() {
  }

  /** Decodes a base64 or base64url secret that must be at least {@code minBytes} long. */
  public static byte[] decodeAtLeast(String name, String value, int minBytes) {
    byte[] bytes = decode(name, value);
    if (bytes.length < minBytes) {
      throw new InvalidSecretException(name,
          "must decode to at least " + minBytes + " bytes, but has " + bytes.length);
    }
    rejectRepeatedPattern(name, bytes);
    return bytes;
  }

  /** Decodes a base64 or base64url secret that must be exactly {@code length} bytes long. */
  public static byte[] decodeExactly(String name, String value, int length) {
    byte[] bytes = decode(name, value);
    if (bytes.length != length) {
      throw new InvalidSecretException(name,
          "must decode to exactly " + length + " bytes, but has " + bytes.length);
    }
    rejectRepeatedPattern(name, bytes);
    return bytes;
  }

  /**
   * Rejects placeholders such as all zero bytes or a short value repeated to the required length:
   * bytes that repeat with a period of at most half their length. For 32 random bytes the chance
   * of a false rejection is below 2^-128.
   */
  private static void rejectRepeatedPattern(String name, byte[] bytes) {
    for (int period = 1; period <= bytes.length / 2; period++) {
      int i = period;
      while (i < bytes.length && bytes[i] == bytes[i - period]) {
        i++;
      }
      if (i == bytes.length) {
        throw new InvalidSecretException(name,
            "is a repeated pattern (for example all bytes equal), not a random value");
      }
    }
  }

  private static byte[] decode(String name, String value) {
    if (value == null || value.isEmpty()) {
      throw new InvalidSecretException(name, "is missing or empty");
    }
    Base64.Decoder decoder;
    if (BASE64.matcher(value).matches()) {
      decoder = Base64.getDecoder();
    } else if (BASE64_URL.matcher(value).matches()) {
      decoder = Base64.getUrlDecoder();
    } else {
      throw new InvalidSecretException(name,
          "is not valid base64 or base64url (whitespace or other characters, or mixed alphabets)");
    }
    try {
      return decoder.decode(value);
    } catch (IllegalArgumentException e) {
      // The cause is dropped on purpose: its message contains a character of the secret.
      throw new InvalidSecretException(name, "is not valid base64 or base64url (wrong length or padding)");
    }
  }
}
