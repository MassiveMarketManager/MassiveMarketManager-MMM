package com.massivemarketmanager.backend.auth;

import java.text.Normalizer;

/** The rules for password text (#102): one place for length, normalisation and well-formedness. */
final class Passwords {

  /** NIST SP 800-63B-4: at least 15 characters when the password is the only factor. */
  static final int MIN_NEW_LENGTH = 15;

  /** Bounds the work per request; far above the 64 characters NIST wants to be allowed. */
  static final int MAX_LENGTH = 128;

  /**
   * Longest text worth normalising, in UTF-16 units: 128 characters need at most 512 when they
   * arrive fully decomposed. Normalising is quadratic for reordered accents, so 8 KB of them would
   * cost as much as a hash, without the limit that applies to hashing.
   */
  private static final int MAX_RAW_LENGTH = 1024;

  private Passwords() {
  }

  /**
   * NFC: the same text can arrive as different characters depending on the device ("ä" as one
   * character, or "a" plus an accent). Without this the owner's own password would not match.
   */
  static String normalize(CharSequence password) {
    return Normalizer.normalize(password, Normalizer.Form.NFC);
  }

  /** Characters as the user counts them (Unicode code points), not bytes or UTF-16 units. */
  static int length(String password) {
    String normalized = normalize(password);
    return normalized.codePointCount(0, normalized.length());
  }

  /** To be checked before anything else is done with a password from a request. */
  static boolean isTooLongToRead(String password) {
    return password.length() > MAX_RAW_LENGTH;
  }

  /** False for half of a surrogate pair ("\ud800" in JSON): not text, and hashing it throws. */
  static boolean isWellFormed(String password) {
    return password.codePoints().noneMatch(c -> c >= Character.MIN_SURROGATE && c <= Character.MAX_SURROGATE);
  }
}
