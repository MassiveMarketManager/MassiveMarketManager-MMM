package com.massivemarketmanager.backend.user;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Locale;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class EmailAddressesTest {

  @Test
  void normalisesTrimmedLowerCaseAndLocaleIndependent() {
    Locale before = Locale.getDefault();
    try {
      Locale.setDefault(Locale.forLanguageTag("tr")); // Turkish: "I".toLowerCase() is a dotless i
      assertThat(EmailAddresses.normalize("  ALICE.Smith@Example.IO ")).isEqualTo("alice.smith@example.io");
    } finally {
      Locale.setDefault(before);
    }
    assertThat(EmailAddresses.normalize(null)).isEmpty();
    // Surrounding whitespace, including a line break, is removed; only the normalised form is used.
    assertThat(EmailAddresses.normalize("a@example.com\r\n")).isEqualTo("a@example.com");
  }

  @ParameterizedTest
  @ValueSource(strings = {"a@example.com", "first.last+tag@sub.example.co.uk", "x_y-z@mail-server.de",
      "O'Brien@example.com"})
  void acceptsOrdinaryAddresses(String email) {
    assertThat(EmailAddresses.isValid(email)).isTrue();
  }

  @ParameterizedTest
  @ValueSource(strings = {
      "", "plain", "@example.com", "a@", "a@localhost", "a@-example.com", "a@example-.com",
      "a..b@example.com", ".a@example.com", "a.@example.com",
      "\"quoted,local@part\"@example.com", "a@[127.0.0.1]", "a b@example.com",
      "ä@example.com", "a@exämple.com", "a@exa\nmple.com", "a@example..com"})
  void rejectsUnusualOrAmbiguousForms(String email) {
    assertThat(EmailAddresses.isValid(email)).as(email).isFalse();
  }

  @Test
  void enforcesLengthLimits() {
    assertThat(EmailAddresses.isValid("a".repeat(64) + "@example.com")).isTrue();
    assertThat(EmailAddresses.isValid("a".repeat(65) + "@example.com")).isFalse();
    String longDomain = ("a".repeat(63) + ".").repeat(4) + "com"; // 259 characters with "x@"
    assertThat(EmailAddresses.isValid("x@" + longDomain)).isFalse();
  }
}
