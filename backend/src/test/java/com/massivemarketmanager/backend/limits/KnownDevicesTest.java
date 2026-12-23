package com.massivemarketmanager.backend.limits;

import static org.assertj.core.api.Assertions.assertThat;

import com.massivemarketmanager.backend.user.User;
import java.time.Duration;
import java.util.Base64;
import org.junit.jupiter.api.Test;

class KnownDevicesTest {

  private static final String SECRET = "dGhlIHNlY3JldCBvZiB0aGUgdGVzdHMsIDMyIGJ5dGVzIQ==";
  private final MutableClock clock = new MutableClock();
  private final KnownDevices devices = new KnownDevices(SECRET, clock);

  private static User user(long id, String hash) {
    return User.builder().id(id).email("u" + id + "@example.com").passwordHash(hash).build();
  }

  @Test
  void recognisesTheDeviceAlsoAfterARestart() {
    String cookie = devices.issue(user(1, "hash"));
    assertThat(devices.isKnown(cookie, user(1, "hash"))).isTrue();
    assertThat(new KnownDevices(SECRET, clock).isKnown(cookie, user(1, "hash"))).isTrue();
    assertThat(devices.issue(user(1, "hash"))).isNotEqualTo(cookie);
  }

  @Test
  void isWorthlessForAnotherAccountAnotherPasswordAnotherKeyAndAfterHalfAYear() {
    String cookie = devices.issue(user(1, "hash"));
    assertThat(devices.isKnown(cookie, user(2, "hash"))).isFalse();
    assertThat(devices.isKnown(cookie, user(1, "hash after a password change"))).isFalse();
    assertThat(devices.isKnown(cookie, user(1, null))).isFalse();
    assertThat(new KnownDevices("YW5vdGhlciBzZWNyZXQgb2YgdGhlIHRlc3RzLCAzMiBieXRlcw==", clock).isKnown(cookie, user(1, "hash"))).isFalse();
    clock.advance(KnownDevices.LIFETIME.minus(Duration.ofSeconds(1)));
    assertThat(devices.isKnown(cookie, user(1, "hash"))).isTrue();
    clock.advance(Duration.ofSeconds(1));
    assertThat(devices.isKnown(cookie, user(1, "hash"))).isFalse();
  }

  @Test
  void refusesEveryChangedOrBrokenValue() {
    byte[] value = Base64.getUrlDecoder().decode(devices.issue(user(1, "hash")));
    for (int i = 0; i < value.length; i++) {
      byte[] changed = value.clone();
      changed[i] ^= 1;
      assertThat(devices.isKnown(Base64.getUrlEncoder().encodeToString(changed), user(1, "hash"))).as("byte %d", i).isFalse();
    }
    for (String broken : new String[] {null, "", "x", "%%%", "a".repeat(5000)}) {
      assertThat(devices.isKnown(broken, user(1, "hash"))).isFalse();
    }
  }
}
