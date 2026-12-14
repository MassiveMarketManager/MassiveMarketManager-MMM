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
      "ab=cd",                                  // padding in the middle
      "abcd=",                                  // padding after a complete group
      "abc==",                                  // too much padding
      "c2VjcmV0c2VjcmV0c2VjcmV0c2VjcmV0c2VjcmV0\r", // .env saved with CRLF
      "c2VjcmV0c2VjcmV0c2VjcmV0c2VjcmV0c2VjcmV0\n", // trailing line break
      "c2VjcmV0c2VjcmV0c2VjcmäV0c2VjcmV0c2VjcmV0", // non-ASCII letter
      "c2VjcmV0c2VjcmV0c2Vjcm V0c2VjcmV0c2VjcmV0"  // non-breaking space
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
    // Base64.Decoder would report "Illegal base64 character 24": the secret's character as a hex
    // code. The message must be the fixed text only.
    String value = std(32, 9).substring(0, 20) + "$" + std(32, 9).substring(21);
    assertThatThrownBy(() -> Secrets.decodeExactly("APP_MASTER_KEY_B64", value, 32))
        .isInstanceOf(InvalidSecretException.class)
        .hasNoCause()
        .hasMessage("APP_MASTER_KEY_B64 is not valid base64 or base64url "
            + "(whitespace or other characters, or mixed alphabets)");
  }

  @Test
  void decoderErrorsDoNotLeakIntoTheMessage() {
    // Passes the character check but fails in Base64.Decoder: the JDK's message is not passed on.
    assertThatThrownBy(() -> Secrets.decodeExactly("APP_MASTER_KEY_B64", "abc==", 32))
        .isInstanceOf(InvalidSecretException.class)
        .hasNoCause()
        .hasMessage("APP_MASTER_KEY_B64 is not valid base64 or base64url (wrong length or padding)");
  }

  @Test
  void rejectsRepeatedPatterns() {
    String allZero = Base64.getEncoder().encodeToString(new byte[32]);
    String changeme = Base64.getEncoder().encodeToString("changemechangemechangemechangeme".getBytes());
    String halfRepeated = Base64.getEncoder().encodeToString(
        concat(bytes(16, 11), bytes(16, 11)));

    for (String value : new String[] {allZero, changeme, halfRepeated}) {
      assertThatThrownBy(() -> Secrets.decodeExactly("APP_MASTER_KEY_B64", value, 32))
          .isInstanceOf(InvalidSecretException.class)
          .hasMessage("APP_MASTER_KEY_B64 is a repeated pattern (for example all bytes equal), "
              + "not a random value");
    }
    assertThatThrownBy(() -> Secrets.decodeAtLeast("JWT_SECRET",
        Base64.getUrlEncoder().encodeToString(new byte[48]), 32))
        .isInstanceOf(InvalidSecretException.class);
  }

  @Test
  void acceptsRandomValues() {
    var random = new java.security.SecureRandom();
    for (int i = 0; i < 1000; i++) {
      byte[] key = new byte[32];
      random.nextBytes(key);
      assertThat(Secrets.decodeExactly("APP_MASTER_KEY_B64",
          Base64.getEncoder().encodeToString(key), 32)).isEqualTo(key);
    }
  }

  private static byte[] concat(byte[] a, byte[] b) {
    byte[] out = new byte[a.length + b.length];
    System.arraycopy(a, 0, out, 0, a.length);
    System.arraycopy(b, 0, out, a.length, b.length);
    return out;
  }
}
