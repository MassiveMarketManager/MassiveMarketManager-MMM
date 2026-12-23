package com.massivemarketmanager.backend.limits;

import static org.assertj.core.api.Assertions.assertThat;

import com.massivemarketmanager.backend.user.User;
import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;

class KnownDevicesTest {

  private static final String SECRET = "dGhlIHNlY3JldCBvZiB0aGUgdGVzdHMsIDMyIGJ5dGVzIQ==";
  private final MutableClock clock = new MutableClock();
  private final KnownDevices devices = new KnownDevices(SECRET, clock);

  private static User user(long id, String email, String hash) {
    return User.builder().id(id).email(email).passwordHash(hash).build();
  }

  private final User owner = user(1, "owner@example.com", "hash");

  @Test
  void recognisesAccountAddressAndPasswordAlsoAfterARestart() {
    var device = new KnownDevices(SECRET, clock).read(devices.issue(owner));

    assertThat(device.accountId()).isEqualTo(1);
    assertThat(devices.isFor(device, "owner@example.com")).isTrue();
    assertThat(devices.isCurrent(device, owner)).isTrue();
    assertThat(devices.issue(owner)).isNotEqualTo(devices.issue(owner));
  }

  @Test
  void isWorthlessForAnotherAccountOrAfterAPasswordChange() {
    var device = devices.read(devices.issue(owner));

    assertThat(devices.isFor(device, "other@example.com")).isFalse();
    assertThat(devices.isFor(null, "owner@example.com")).isFalse();
    assertThat(devices.isCurrent(device, user(2, "owner@example.com", "hash"))).isFalse();
    assertThat(devices.isCurrent(device, user(1, "owner@example.com", "hash after a change"))).isFalse();
    assertThat(devices.isCurrent(device, user(1, "owner@example.com", null))).isFalse();
  }

  @Test
  void expiresAfterHalfAYear() {
    String cookie = devices.issue(owner);
    clock.advance(KnownDevices.LIFETIME.minus(Duration.ofSeconds(1)));
    assertThat(devices.read(cookie)).isNotNull();
    clock.advance(Duration.ofSeconds(1));
    assertThat(devices.read(cookie)).isNull();
  }

  @Test
  void refusesEveryChangedOrBrokenValue() {
    byte[] value = Base64.getUrlDecoder().decode(devices.issue(owner));
    for (int i = 0; i < value.length; i++) {
      byte[] changed = value.clone();
      changed[i] ^= 1;
      assertThat(devices.read(Base64.getUrlEncoder().encodeToString(changed))).as("byte %d", i).isNull();
    }
    for (String broken : new String[] {null, "", "x", "%%%", "a".repeat(5000)}) {
      assertThat(devices.read(broken)).isNull();
    }
  }

  @Test
  void needsItsOwnKeyNotTheOneOfTheTokens() throws Exception {
    assertThat(new KnownDevices("YW5vdGhlciBzZWNyZXQgb2YgdGhlIHRlc3RzLCAzMiBieXRlcw==", clock).read(devices.issue(owner))).isNull();

    byte[] value = Base64.getUrlDecoder().decode(devices.issue(owner));
    byte[] signed = Arrays.copyOf(value, value.length - 32);
    Mac mac = Mac.getInstance("HmacSHA256");
    mac.init(new SecretKeySpec(Base64.getDecoder().decode(SECRET), "HmacSHA256"));
    mac.update("cookie\n".getBytes());
    assertThat(mac.doFinal(signed)).isNotEqualTo(Arrays.copyOfRange(value, value.length - 32, value.length));
  }

  @Test
  void theCookieIsOutOfReachForScriptsAndOtherSites() {
    assertThat(devices.cookie(owner).toString()).startsWith("mmm_device=")
        .contains("; HttpOnly").contains("; Secure").contains("; SameSite=Strict").contains("; Path=/api/auth/sign-in");
  }
}
