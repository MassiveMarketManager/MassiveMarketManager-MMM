package com.massivemarketmanager.backend.config;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class PasswordConfigTest {

  @Test
  void oneHashPerCoreButNeverMoreThanFourUnlessConfigured() {
    assertThat(PasswordConfig.slots(0, 1)).isEqualTo(1);
    assertThat(PasswordConfig.slots(0, 2)).isEqualTo(2);
    assertThat(PasswordConfig.slots(0, 12)).isEqualTo(4);
    assertThat(PasswordConfig.slots(6, 2)).isEqualTo(6);
  }
}
