package com.massivemarketmanager.backend.limits;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

class ClientAddressTest {

  @Test
  void aPublicAddressIsItsOwnClient() {
    assertThat(ClientAddress.key("203.0.113.7")).isEqualTo("203.0.113.7");
    assertThat(ClientAddress.key("::ffff:203.0.113.7")).isEqualTo("203.0.113.7");
    assertThat(ClientAddress.key("100.63.255.255")).isEqualTo("100.63.255.255");
  }

  @Test
  void oneIpv6NetworkIsOneClient() {
    assertThat(ClientAddress.key("2001:db8:1:2::1")).isEqualTo(ClientAddress.key("2001:db8:1:2:ffff::9"));
    assertThat(ClientAddress.key("2001:db8:1:2::1")).isNotEqualTo(ClientAddress.key("2001:db8:1:3::1"));
  }

  /** Our own gateway, private networks, and whatever a wrongly configured proxy might pass on. */
  @ParameterizedTest
  @NullSource
  @ValueSource(strings = {"", "10.231.7.1", "172.23.0.1", "192.168.1.5", "127.0.0.1", "169.254.1.1", "100.64.0.1", "0.0.0.0",
      "::1", "fe80::1", "fd00::1", "garbage", "example.com", "203.0.113.7, 10.0.0.1", "203.0.113.7:4711", "999.1.1.1"})
  void everythingElseIsUnknown(String address) {
    assertThat(ClientAddress.key(address)).isEqualTo(ClientAddress.UNKNOWN);
  }
}
