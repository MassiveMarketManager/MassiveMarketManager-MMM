package com.massivemarketmanager.backend.encryption;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.massivemarketmanager.backend.config.InvalidSecretException;
import java.security.SecureRandom;
import java.util.Base64;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;

class CryptoServiceTest {

  private static CryptoService serviceWithKey(String key) {
    var service = new CryptoService();
    ReflectionTestUtils.setField(service, "masterKeyB64", key);
    return service;
  }

  private static String randomBase64(int bytes) {
    byte[] b = new byte[bytes];
    new SecureRandom().nextBytes(b);
    return Base64.getEncoder().encodeToString(b);
  }

  @ParameterizedTest
  @ValueSource(ints = {16, 31, 33, 48})
  void initFailsForAKeyOfWrongLength(int length) {
    assertThatThrownBy(serviceWithKey(randomBase64(length))::init)
        .isInstanceOf(InvalidSecretException.class)
        .hasMessage("APP_MASTER_KEY_B64 must decode to exactly 32 bytes, but has " + length);
  }

  @Test
  void initFailsForAMissingOrMalformedKey() {
    assertThatThrownBy(serviceWithKey(null)::init).isInstanceOf(InvalidSecretException.class);
    assertThatThrownBy(serviceWithKey("")::init).isInstanceOf(InvalidSecretException.class);
    assertThatThrownBy(serviceWithKey("not a key")::init).isInstanceOf(InvalidSecretException.class);
  }

  @Test
  void encryptsAndDecryptsWithAValidKey() {
    var service = serviceWithKey(randomBase64(32));
    service.init();
    String privateKey = "0x" + "ab".repeat(32);

    String encrypted = service.encryptHexPrivKey(privateKey);

    assertThat(encrypted).doesNotContain("abab");
    assertThat(service.decryptToHexPrivKey(encrypted)).isEqualTo(privateKey);
  }
}
