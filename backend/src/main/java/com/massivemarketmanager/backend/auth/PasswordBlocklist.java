package com.massivemarketmanager.backend.auth;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Component;

/**
 * Passwords that are long enough but still among the first an attacker tries. Works offline:
 * <ul>
 *   <li>known common passwords (ops/passwords/build_blocklist.py; stored as digests);</li>
 *   <li>one piece repeated ("passwordpassword"), runs on the keyboard or alphabet, hardly any
 *       different characters;</li>
 *   <li>little more than a typical password word, the name of this service or parts of the user's
 *       own address. Digits do not count: a name plus a date of birth is easy to guess.</li>
 * </ul>
 * Digits and symbols around a text do not hide it ("passwordpassword1!").
 */
@Component
class PasswordBlocklist {

  private static final String LIST = "passwords/common-long-passwords.txt";
  private static final int DIGEST_CHARS = 16;

  private static final List<String> RUNS = List.of(
      "0123456789", "abcdefghijklmnopqrstuvwxyz",
      "qwertyuiopasdfghjklzxcvbnm", "qwertzuiopasdfghjklyxcvbnm", "azertyuiopqsdfghjklmwxcvbn",
      "йцукенгшщзхъфывапролджэячсмитьбю", "абвгдеёжзийклмнопрстуфхцчшщъыьэюя");

  private static final List<String> EXPECTED_WORDS = List.of(
      "massivemarketmanager", "massive", "market", "manager", "mmm",
      "password", "passwort", "passw0rd", "пароль", "qwerty", "qwertz", "letmein", "welcome", "iloveyou", "admin", "login");
  /** Shorter parts of an address ("me", "info") say nothing. */
  private static final int MIN_WORD = 4;
  /** Different letters or symbols that must remain besides the words above. */
  private static final int MIN_OTHER_CHARACTERS = 6;
  private static final int MIN_DIFFERENT_CHARACTERS = 5;
  /** What is left without the digits and symbols around it is only judged from this length on. */
  private static final int MIN_CORE = 8;

  private final Set<String> common;
  private final List<String> runs;

  @Autowired
  PasswordBlocklist() {
    this(new ClassPathResource(LIST));
  }

  PasswordBlocklist(Resource list) {
    common = load(list);
    runs = RUNS.stream().map(run -> run.repeat(Passwords.MAX_LENGTH / run.length() + 2))
        .flatMap(run -> Stream.of(run, new StringBuilder(run).reverse().toString())).toList();
  }

  private static Set<String> load(Resource list) {
    try (var in = new BufferedReader(new InputStreamReader(
        list.getInputStream(), StandardCharsets.US_ASCII))) {
      Set<String> digests = in.lines().collect(Collectors.toUnmodifiableSet());
      if (digests.size() < 10_000) { // truncated or replaced file: do not start without the check
        throw new IllegalStateException(LIST + " is incomplete");
      }
      return digests;
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  boolean contains(String password, String email) {
    String text = Passwords.normalize(password).toLowerCase(Locale.ROOT);
    String core = withoutDigitsAndSymbolsAround(text);
    return text.codePoints().distinct().count() < MIN_DIFFERENT_CHARACTERS
        || isPredictable(text)
        || (core.length() >= MIN_CORE && isPredictable(core))
        || isMostlyExpectedWords(text, email);
  }

  private boolean isPredictable(String text) {
    return common.contains(SecureTokens.sha256Hex(text).substring(0, DIGEST_CHARS))
        || isRepeated(text)
        || runs.stream().anyMatch(run -> run.contains(text));
  }

  private static String withoutDigitsAndSymbolsAround(String text) {
    int from = 0;
    int to = text.length();
    while (from < to && !Character.isLetter(text.codePointAt(from))) {
      from += Character.charCount(text.codePointAt(from));
    }
    while (to > from && !Character.isLetter(text.codePointBefore(to))) {
      to -= Character.charCount(text.codePointBefore(to));
    }
    return text.substring(from, to);
  }

  /** The text is one piece of at most half its length, over and over (the last one may be cut). */
  private static boolean isRepeated(String text) {
    for (int piece = 1; piece <= text.length() / 2; piece++) {
      if (text.startsWith(text.substring(piece))) {
        return true;
      }
    }
    return false;
  }

  private static boolean isMostlyExpectedWords(String text, String email) {
    int at = email.lastIndexOf('@');
    String[] domain = email.substring(at + 1).split("\\.");
    List<String> words = Stream.of(
            EXPECTED_WORDS.stream(),
            Stream.of(email.substring(0, Math.max(at, 0)).split("[^\\p{L}\\p{N}]+")),
            Stream.of(domain).limit(Math.max(domain.length - 1, 0))) // without the top-level domain
        .flatMap(s -> s)
        .filter(word -> word.length() >= MIN_WORD || EXPECTED_WORDS.contains(word))
        .sorted(Comparator.comparingInt(String::length).reversed())
        .toList();
    String rest = text;
    for (String word : words) {
      rest = rest.replace(word, " ");
    }
    return !rest.equals(text) && rest.codePoints()
        .filter(c -> !Character.isDigit(c) && !Character.isWhitespace(c)).distinct().count() < MIN_OTHER_CHARACTERS;
  }
}
