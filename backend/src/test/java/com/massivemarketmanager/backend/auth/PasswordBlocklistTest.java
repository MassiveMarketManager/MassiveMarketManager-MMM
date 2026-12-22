package com.massivemarketmanager.backend.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.io.ByteArrayResource;

class PasswordBlocklistTest {

  private static final String EMAIL = "anna.schmidt@birnbaum.example.com";
  private final PasswordBlocklist blocklist = new PasswordBlocklist();

  /** Without a complete list the application must not start. */
  @Test
  void aDamagedListStopsTheStart() {
    var damaged = new ByteArrayResource("0123456789abcdef\n".getBytes(StandardCharsets.US_ASCII));
    assertThatThrownBy(() -> new PasswordBlocklist(damaged)).hasMessageContaining("incomplete");
  }

  @ParameterizedTest
  @ValueSource(strings = {
      "zaqwertyuiop123", "ZaqWertyuiop123",                      // known list, any case
      "passwordpassword", "aaaaaaaaaaaaaaaa", "abc123abc123abc1", // one piece repeated
      "123456789012345", "234567890123456", "12345678901234567", "0987654321098765", "abcdefghijklmnop",
      "password1234567", "passwordpassword1", "Passwort!2027!!!", "sunshinesunshine99", "qwertyuiopasdf1!",
      "aaaaaaaaaaaaaab", "121212121212123",                      // hardly any different characters "qwertyuiopasdfgh", "zyxwvutsrqponml", "йцукенгшщзхъфыв",
      "MassiveMarketManager", "massivemarketmanager2027!", "MMM-Market-Manager-1", // this service
      "anna.schmidt1990!", "AnnaSchmidt-Birnbaum", "anna.schmidt@birnbaum.example.com",
      "anna.schmidt12345678", "annaschmidt12.03.1990", "Schmidt!!!!!!!!!!!"}) // own address
  void refusesWhatAnAttackerTriesFirst(String password) {
    assertThat(blocklist.contains(password, EMAIL)).isTrue();
  }

  @ParameterizedTest
  @ValueSource(strings = {
      "correct horse battery staple", "vier Birnen im Schnee", "четыре слова подряд",
      "my market stall smells of fish", "anna sings under seven bridges", // one expected word is fine
      "kX9#vQ2$mL7@pR4!", "kX#v market $%&!?*(){}", "hahaha says the old crow", "aaaaaaaa but then different"})
  void acceptsOtherPasswords(String password) {
    assertThat(blocklist.contains(password, EMAIL)).isFalse();
  }
}
