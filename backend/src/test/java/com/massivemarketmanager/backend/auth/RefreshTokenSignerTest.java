package com.massivemarketmanager.backend.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import com.massivemarketmanager.backend.auth.RefreshTokenSigner.Genuine;
import com.massivemarketmanager.backend.limits.MutableClock;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.Random;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;

class RefreshTokenSignerTest {

  private static final String SECRET = "dGhlIHNlY3JldCBvZiB0aGUgdGVzdHMsIDMyIGJ5dGVzIQ==";
  private final MutableClock clock = new MutableClock();
  private final RefreshTokenSigner signer = new RefreshTokenSigner(SECRET, clock);
  private final Instant sessionEnd = clock.instant().plus(Duration.ofHours(4));

  @Test
  void recognisesSessionAndUserAlsoAfterARestart() {
    String token = signer.issue(70, 7, sessionEnd);

    assertThat(new RefreshTokenSigner(SECRET, clock).read(token)).contains(new Genuine(70, 7, token));
    assertThat(signer.issue(70, 7, sessionEnd)).isNotEqualTo(token);
  }

  @Test
  void isNotGenuineOnceTheSessionIsOver() {
    String token = signer.issue(70, 7, sessionEnd);
    clock.advance(Duration.ofHours(4).minusMillis(1));
    assertThat(signer.read(token)).isPresent();
    clock.advance(Duration.ofMillis(1));
    assertThat(signer.read(token)).isEmpty();
  }

  /** Read before any limit counts: an exception would be an unlimited error 500. The seed is fixed. */
  @Test
  void randomValuesAreRefusedWithoutAnException() {
    var random = new Random(103);
    for (int i = 0; i < 10_000; i++) {
      byte[] bytes = new byte[i % 2 == 0 ? 88 : random.nextInt(200)];
      random.nextBytes(bytes);
      String encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
      byte[] rightLength = new byte[RefreshTokenSigner.LENGTH];
      random.nextBytes(rightLength);
      String raw = new String(rightLength, StandardCharsets.ISO_8859_1);
      assertThatCode(() -> assertThat(signer.read(encoded)).isEmpty()).as(encoded).doesNotThrowAnyException();
      assertThatCode(() -> assertThat(signer.read(raw)).isEmpty()).as(encoded).doesNotThrowAnyException();
    }
    assertThat(signer.read((String) null)).isEmpty();
  }

  /** The last character has unused bits: 15 other ones mean the same bytes and must not be a second token. */
  @Test
  void aGenuineTokenHasOnlyOneSpelling() {
    String genuine = signer.issue(70, 7, sessionEnd);
    assertThat(genuine).hasSize(RefreshTokenSigner.LENGTH);
    for (int i = 0; i < genuine.length(); i++) {
      for (char c : "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_=+/ é".toCharArray()) {
        String changed = genuine.substring(0, i) + c + genuine.substring(i + 1);
        assertThat(signer.read(changed).isPresent()).as(changed).isEqualTo(changed.equals(genuine));
      }
    }
    for (String longer : new String[] {genuine + "=", genuine + "==", genuine + "A", " " + genuine}) {
      assertThat(signer.read(longer)).as(longer).isEmpty();
    }
  }

  @Test
  void needsItsOwnKeyNotTheOneOfTheAccessTokens() throws Exception {
    String token = signer.issue(70, 7, sessionEnd);
    assertThat(new RefreshTokenSigner("YW5vdGhlciBzZWNyZXQgb2YgdGhlIHRlc3RzLCAzMiBieXRlcw==", clock).read(token)).isEmpty();

    byte[] value = Base64.getUrlDecoder().decode(token);
    Mac mac = Mac.getInstance("HmacSHA256");
    mac.init(new SecretKeySpec(Base64.getDecoder().decode(SECRET), "HmacSHA256"));
    byte[] signed = Arrays.copyOf(value, value.length - 32);
    System.arraycopy(mac.doFinal(signed), 0, value, signed.length, 32);
    assertThat(signer.read(Base64.getUrlEncoder().withoutPadding().encodeToString(value))).isEmpty();
  }
}
