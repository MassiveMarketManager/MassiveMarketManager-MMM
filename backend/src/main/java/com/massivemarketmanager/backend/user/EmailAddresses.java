package com.massivemarketmanager.backend.user;

import java.text.Normalizer;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * The one place that decides what an e-mail address is: how it is normalised (stored, compared and
 * mailed in this form) and which syntax is accepted.
 *
 * <p>Accepted is a deliberately strict subset of RFC 5321: ASCII only, a dot-atom local part of at
 * most 64 characters, a domain of letters, digits and hyphens with at least two labels, at most
 * 254 characters in total. Quoted local parts, IP-literal domains and non-ASCII addresses are
 * rejected: they are rarely real, and they are where different parsers (ours, the mail server's,
 * the recipient's) start to disagree about which mailbox an address means.
 */
public final class EmailAddresses {

  public static final int MAX_LENGTH = 254;
  private static final int MAX_LOCAL_PART = 64;

  private static final String ATOM = "[a-z0-9!#$%&'*+/=?^_`{|}~-]+";
  private static final String LABEL = "[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?";
  private static final Pattern STRICT =
      Pattern.compile(ATOM + "(?:\\." + ATOM + ")*@" + LABEL + "(?:\\." + LABEL + ")+");

  private EmailAddresses() {
  }

  /** Trimmed, NFC-normalised, lower case (locale-independent); "" for null. */
  public static String normalize(String raw) {
    if (raw == null) {
      return "";
    }
    return Normalizer.normalize(raw.strip(), Normalizer.Form.NFC).toLowerCase(Locale.ROOT);
  }

  /** Whether the normalised form of {@code raw} is an address this application accepts. */
  public static boolean isValid(String raw) {
    if (raw == null || raw.strip().length() > MAX_LENGTH) {
      return false; // before normalising, which is expensive for long texts full of accents
    }
    String email = normalize(raw);
    int at = email.indexOf('@');
    return !email.isEmpty()
        && email.length() <= MAX_LENGTH
        && at > 0 && at <= MAX_LOCAL_PART
        && STRICT.matcher(email).matches();
  }
}
