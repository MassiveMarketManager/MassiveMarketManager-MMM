package com.massivemarketmanager.backend.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Base64;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.Test;

class SecretsTest {

  private static String std(int bytes, int fill) {
    return Base64.getEncoder().encodeToString(bytes(bytes, fill));
  }

  private static byte[] bytes(int length, int fill) {
    byte[] b = new byte[length];
    for (int i = 0; i < length; i++) {
      b[i] = (byte) (fill + i * 7);
    }
    return b;
  }

  @Test
  void acceptsBase64AndBase64UrlWithAndWithoutPadding() {
    byte[] raw = bytes(48, 0xF8); // produces '+', '/', '-' and '_' in the encodings
    String std = Base64.getEncoder().encodeToString(raw);
    String url = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);

    assertThat(Secrets.decodeAtLeast("JWT_SECRET", std, 32)).isEqualTo(raw);
    assertThat(Secrets.decodeAtLeast("JWT_SECRET", url, 32)).isEqualTo(raw);
    assertThat(Secrets.decodeExactly("APP_MASTER_KEY_B64", std(32, 1), 32)).hasSize(32);
  }

  @ParameterizedTest
  @NullAndEmptySource
  void rejectsMissingOrEmpty(String value) {
    assertThatThrownBy(() -> Secrets.decodeAtLeast("JWT_SECRET", value, 32))
        .isInstanceOf(InvalidSecretException.class)
        .hasMessage("JWT_SECRET is missing or empty");
  }

  @ParameterizedTest
  @ValueSource(strings = {
      "root",                                   // the incident's token: valid characters, too short
      "not base64 at all!",
      " c2VjcmV0c2VjcmV0c2VjcmV0c2VjcmV0c2VjcmV0", // leading whitespace
      "c2VjcmV0c2VjcmV0\nc2VjcmV0c2VjcmV0c2VjcmV0", // line break
      "ab+cd-efgh",                             // mixed alphabets
      "abcde",                                  // impossible length
      "ab=cd"                                   // padding in the middle
  })
  void rejectsMalformedOrShortValuesWithoutRevealingThem(String value) {
    assertThatThrownBy(() -> Secrets.decodeAtLeast("JWT_SECRET", value, 32))
        .isInstanceOf(InvalidSecretException.class)
        .hasNoCause()
        .satisfies(e -> {
          assertThat(e.getMessage()).startsWith("JWT_SECRET ");
          assertThat(e.getMessage()).doesNotContain(value.strip());
        });
  }

  @Test
  void rejectsJwtSecretShorterThan32Bytes() {
    assertThatThrownBy(() -> Secrets.decodeAtLeast("JWT_SECRET", std(31, 3), 32))
        .isInstanceOf(InvalidSecretException.class)
        .hasMessage("JWT_SECRET must decode to at least 32 bytes, but has 31");
    assertThat(Secrets.decodeAtLeast("JWT_SECRET", std(32, 3), 32)).hasSize(32);
  }

  @ParameterizedTest
  @ValueSource(ints = {16, 31, 33, 64})
  void rejectsMasterKeyOfWrongLength(int length) {
    assertThatThrownBy(() -> Secrets.decodeExactly("APP_MASTER_KEY_B64", std(length, 5), 32))
        .isInstanceOf(InvalidSecretException.class)
        .hasMessage("APP_MASTER_KEY_B64 must decode to exactly 32 bytes, but has " + length);
  }

  @Test
  void invalidCharacterDoesNotLeakIntoTheMessage() {
    // Base64.Decoder would report "Illegal base64 character 24"; the secret's character must not
    // reach the message, neither literally nor as a hex code.
    String value = std(32, 9).substring(0, 20) + "$" + std(32, 9).substring(21);
    assertThatThrownBy(() -> Secrets.decodeExactly("APP_MASTER_KEY_B64", value, 32))
        .isInstanceOf(InvalidSecretException.class)
        .hasNoCause()
        .satisfies(e -> assertThat(e.getMessage()).doesNotContain("$").doesNotContain("24"));
  }
}
