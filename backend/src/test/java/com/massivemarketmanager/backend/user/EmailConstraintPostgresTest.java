package com.massivemarketmanager.backend.user;

import static org.assertj.core.api.Assertions.assertThat;

import com.massivemarketmanager.backend.PostgresTestDatabase;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** The database accepts exactly the addresses the application stores (V6), also past the application. */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class EmailConstraintPostgresTest extends PostgresTestDatabase {

  @Autowired UserRepository users;
  @Autowired JdbcTemplate jdbc;
  private Long id;

  @BeforeEach
  void aUser() {
    id = users.save(User.builder().email("constraint-" + System.nanoTime() + "@example.com").build()).getId();
  }

  private boolean databaseAccepts(String email) {
    try {
      jdbc.update("update users set email = ? where id = ?", email, id);
      return true;
    } catch (DataIntegrityViolationException e) { // the constraint, or longer than the column
      return false;
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {
      "Alice@example.com", "alice@Example.com", " alice@example.com", "alice@example.com ", "alice@example.com\n",
      "alic\u00e9@example.com", "alice\u0301@example.com", "alice@ex\u00e4mple.com", "\u0430lice@example.com",
      "alice", "@example.com", "alice@", "alice@localhost", "a@b@example.com", "al..ice@example.com", "",
      "\"al ice\"@example.com", "alice@[127.0.0.1]", "alice@-example.com", "alice@example-.com"})
  void refusesEverythingElse(String email) {
    assertThat(databaseAccepts(email)).isFalse();
  }

  @Test
  void acceptsOrdinaryAddressesAndExactLimits() {
    String label = "d".repeat(63);
    String longest = "l".repeat(64) + "@" + label + "." + label + "." + "d".repeat(61); // 254
    assertThat(longest).hasSize(254);
    for (String email : List.of("alice@example.com", "o'brien+tag@mail.example.co.uk", "a.b_c-d@x1.de", longest)) {
      assertThat(databaseAccepts(email)).as(email).isTrue();
    }
    assertThat(databaseAccepts("l".repeat(65) + "@example.com")).isFalse();
    assertThat(databaseAccepts(longest + "d")).isFalse();
    assertThat(databaseAccepts("a@" + label + "d.com")).isFalse();
  }

  /** One rule written twice (Java and SQL): the two must agree on any text, not just on examples. */
  @Test
  void agreesWithTheApplicationOnRandomText() {
    String[] pieces = {"a", "z", "0", "9", "Z", "@", "@", ".", ".", "-", "_", "+", "'", "`", "~", "{", "|", "\\", "/",
        "^", "$", "[", "]", "(", ",", ";", ":", "\"", " ", "\t", "\n", "\u00e4", "\u0131", "\u212a", "example", "com",
        "@example.com", "@x.de", "a".repeat(62)};
    Random random = new Random(102);
    int accepted = 0;
    for (int i = 0; i < 6000; i++) {
      boolean fromValid = i % 2 == 0; // a valid address with up to two changes, or free text
      var text = new StringBuilder(fromValid ? "al-ice.b+1@mail.ex-ample.com" : "");
      for (int n = fromValid ? random.nextInt(3) : 1 + random.nextInt(6); n > 0; n--) {
        int at = fromValid ? random.nextInt(text.length()) : text.length();
        text.replace(at, Math.min(at + random.nextInt(2), text.length()), pieces[random.nextInt(pieces.length)]);
      }
      String email = text.toString();
      boolean expected = EmailAddresses.isValid(email) && EmailAddresses.normalize(email).equals(email);
      assertThat(databaseAccepts(email)).as("%s", email).isEqualTo(expected);
      accepted += expected ? 1 : 0;
    }
    assertThat(accepted).as("the sample must contain valid addresses too").isBetween(1000, 5000);
  }
}
