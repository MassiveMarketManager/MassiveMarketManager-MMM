package com.massivemarketmanager.backend.auth;

import static org.assertj.core.api.Assertions.assertThat;

import jakarta.validation.Validation;
import jakarta.validation.Validator;
import org.junit.jupiter.api.Test;

class ValidPasswordTest {

  private final Validator validator = Validation.buildDefaultValidatorFactory().getValidator();

  private boolean newPasswordAccepted(String password) {
    return validator.validate(new VerifyRequest("t", "a@example.com", password)).isEmpty();
  }

  private boolean signInAccepted(String password) {
    return validator.validate(new SignInRequestDto("a@example.com", password)).isEmpty();
  }

  @Test
  void aNewPasswordHas15To128Characters() {
    assertThat(newPasswordAccepted("a".repeat(14))).isFalse();
    assertThat(newPasswordAccepted("a".repeat(15))).isTrue();
    assertThat(newPasswordAccepted("a".repeat(128))).isTrue();
    assertThat(newPasswordAccepted("a".repeat(129))).isFalse();
    assertThat(newPasswordAccepted(null)).isFalse();
    assertThat(newPasswordAccepted(" ".repeat(20))).isFalse();
  }

  /** Characters as the user sees them, not bytes or UTF-16 units. */
  @Test
  void countsCharactersNotBytes() {
    assertThat(newPasswordAccepted("я".repeat(128))).isTrue();              // 256 bytes
    assertThat(newPasswordAccepted("\ud83d\udd11".repeat(14))).isFalse();   // 14 emoji, 28 UTF-16 units
    assertThat(newPasswordAccepted("\ud83d\udd11".repeat(128))).isTrue();   // 512 bytes
    assertThat(newPasswordAccepted("a\u0308".repeat(14))).isFalse();        // 14 times "ä", 28 code points raw
  }

  @Test
  void spacesAndAnyScriptAreAllowed() {
    assertThat(newPasswordAccepted("drei Birnen, zwei Äpfel")).isTrue();
    assertThat(newPasswordAccepted("четыре слова подряд")).isTrue();
  }

  @Test
  void signInHasNoMinimumButTheSameMaximum() {
    assertThat(signInAccepted("short")).isTrue(); // simply a wrong password: 401, not 400
    assertThat(signInAccepted("a".repeat(129))).isFalse();
  }

  /** Half a surrogate pair is not text; hashing it throws, which would be a 500 for anyone. */
  @Test
  void brokenTextIsRefusedEverywhere() {
    assertThat(newPasswordAccepted("fifteen characters \ud800")).isFalse();
    assertThat(signInAccepted("broken \udc00 text")).isFalse();
  }
}
