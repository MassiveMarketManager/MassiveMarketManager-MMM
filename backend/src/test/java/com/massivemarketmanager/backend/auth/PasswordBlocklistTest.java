package com.massivemarketmanager.backend.auth;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class PasswordBlocklistTest {

  private static final String EMAIL = "anna.schmidt@birnbaum.example.com";
  private final PasswordBlocklist blocklist = new PasswordBlocklist();

  @ParameterizedTest
  @ValueSource(strings = {
      "zaqwertyuiop123", "ZaqWertyuiop123",                      // known list, any case
      "passwordpassword", "aaaaaaaaaaaaaaaa", "abc123abc123abc1", // one piece repeated
      "123456789012345", "abcdefghijklmnop", "qwertyuiopasdfgh", "zyxwvutsrqponml", "йцукенгшщзхъфыв",
      "MassiveMarketManager", "massivemarketmanager2027!", "MMM-Market-Manager-1", // this service
      "anna.schmidt1990!", "AnnaSchmidt-Birnbaum", "anna.schmidt@birnbaum.example.com"}) // own address
  void refusesWhatAnAttackerTriesFirst(String password) {
    assertThat(blocklist.contains(password, EMAIL)).isTrue();
  }

  @ParameterizedTest
  @ValueSource(strings = {
      "correct horse battery staple", "vier Birnen im Schnee", "четыре слова подряд",
      "my market stall smells of fish", "anna sings under seven bridges", // one expected word is fine
      "kX9#vQ2$mL7@pR4!", "aaaaaaaa but then different"})
  void acceptsOtherPasswords(String password) {
    assertThat(blocklist.contains(password, EMAIL)).isFalse();
  }
}
