package com.massivemarketmanager.backend.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.massivemarketmanager.backend.BackendApplication;
import com.massivemarketmanager.backend.auth.InvitationService.Outcome;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.ConnectException;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;

/** The dialogue of the invitation command, without Spring and database. */
class InvitationCommandTest {

  private static final String ADDRESS = "alice@example.com";

  private final InvitationService service = mock(InvitationService.class);
  private final ByteArrayOutputStream out = new ByteArrayOutputStream();
  private final ByteArrayOutputStream err = new ByteArrayOutputStream();
  private boolean started;

  private int run(String input, String... args) {
    return new InvitationCommand(new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)),
        new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8),
        work -> {
          started = true;
          return work.apply(service);
        }).execute(args);
  }

  private String printed() {
    return out.toString(StandardCharsets.UTF_8) + err.toString(StandardCharsets.UTF_8);
  }

  @Test
  void showsTheNormalisedAddressAndInvitesAfterAYes() {
    when(service.invite(ADDRESS)).thenReturn(Outcome.INVITED);

    assertThat(run("  Alice@Example.COM \nyes\n", "invitations", "invite")).isEqualTo(InvitationCommand.DONE);

    verify(service).invite(ADDRESS);
    assertThat(printed()).contains("Invite " + ADDRESS + " ?").contains("Invited.");
  }

  @Test
  void revokes() {
    when(service.revoke(ADDRESS)).thenReturn(Outcome.REVOKED);

    assertThat(run(ADDRESS + "\nyes\n", "invitations", "revoke")).isEqualTo(InvitationCommand.DONE);
    verify(service).revoke(ADDRESS);
  }

  /** End of input is a no, at both questions. Nothing is even started. */
  @ParameterizedTest
  @ValueSource(strings = {"", "alice@example.com", "alice@example.com\n", "alice@example.com\n\n",
      "alice@example.com\nno\n", "alice@example.com\ny\n", "alice@example.com\nYES!\n"})
  void anythingButYesIsANo(String input) {
    assertThat(run(input, "invitations", "invite")).isEqualTo(InvitationCommand.NOT_CONFIRMED);
    assertThat(started).isFalse();
    assertThat(printed()).contains("Not confirmed. Nothing was changed.");
  }

  @ParameterizedTest
  @ValueSource(strings = {"not an address", " ", "b\u001b[2Jad@example.com", "\u0430lice@example.com" /* Cyrillic a */})
  void anInvalidAddressIsRefusedAndNotRepeated(String line) {
    assertThat(run(line + "\nyes\n", "invitations", "invite")).isEqualTo(InvitationCommand.USAGE);
    assertThat(started).isFalse();
    assertThat(printed()).contains("not an e-mail address the application accepts")
        .doesNotContain("not an address", "\u001b", "lice@example.com");
  }

  /** Whatever the service gets instead of "invite" or "revoke": usage, and nothing is started. */
  @ParameterizedTest
  @ValueSource(strings = {"", "invitations", "invitations ", "invitations Invite", "invitations --help",
      "invitations --spring.main.web-application-type=servlet", "invitations invite alice@example.com",
      "invitations alice@example.com", "invitation invite", "web"})
  void everythingElseShowsTheUsageWithoutRepeatingTheArguments(String line) {
    String[] args = line.isEmpty() ? new String[0] : line.split(" ", -1);

    assertThat(run(ADDRESS + "\nyes\n", args)).isEqualTo(InvitationCommand.USAGE);

    assertThat(started).isFalse();
    verifyNoInteractions(service);
    assertThat(printed()).contains("Usage: bash ops/invitations.sh invite|revoke").doesNotContain(ADDRESS);
  }

  @ParameterizedTest
  @EnumSource(value = Outcome.class, names = {"INVITED", "REVOKED"}, mode = EnumSource.Mode.EXCLUDE)
  void everyOtherOutcomeSaysThatNothingChanged(Outcome outcome) {
    when(service.invite(any())).thenReturn(outcome);

    assertThat(run(ADDRESS + "\nyes\n", "invitations", "invite")).isEqualTo(InvitationCommand.UNCHANGED);
    assertThat(printed()).contains("Nothing changed: ");
  }

  /** The message of an exception could quote the address, e.g. of a unique violation. */
  @Test
  void aFailureIsExplainedWithoutTheMessageOfTheException() {
    when(service.invite(any())).thenThrow(new IllegalStateException("for " + ADDRESS,
        new SQLException("Key (email)=(" + ADDRESS + ") already exists", "23505")));

    assertThat(run(ADDRESS + "\nyes\n", "invitations", "invite")).isEqualTo(InvitationCommand.FAILED);

    assertThat(err.toString(StandardCharsets.UTF_8)).contains("The command failed (SQLException, SQLState 23505)")
        .doesNotContain(ADDRESS).doesNotContain("\tat ");
  }

  @Test
  void failuresOfTheConnectionAreRecognised() {
    assertThat(InvitationCommand.explain(new RuntimeException(new SQLException("x", "08001")))).contains("cannot be reached");
    assertThat(InvitationCommand.explain(new RuntimeException(new SQLException("x", "57P03")))).contains("cannot be reached");
    assertThat(InvitationCommand.explain(new RuntimeException(new ConnectException("x")))).contains("cannot be reached");
    assertThat(InvitationCommand.explain(new RuntimeException(new SQLException("x", "28P01")))).contains("refused the login");
  }

  /** A connection lost right after the commit looks like any other: never promise that nothing changed. */
  @ParameterizedTest
  @ValueSource(strings = {"08006", "57P03", "23505"})
  void afterAnUncertainFailureTheMessageWarnsOfASecondInvitation(String sqlState) {
    assertThat(InvitationCommand.explain(new RuntimeException(new SQLException("x", sqlState))))
        .contains("not certain whether anything was changed", "may send a second invitation")
        .doesNotContain("Nothing was changed");
  }

  /** The image starts the web application without arguments; a word never does, also a misspelled one. */
  @ParameterizedTest
  @CsvSource({"'',false", "--server.port=1,false", "invitations,true", "invitatons,true", "invite,true"})
  void aWordAsFirstArgumentIsACommand(String first, boolean command) {
    assertThat(BackendApplication.isCommand(first.isEmpty() ? new String[0] : new String[] {first})).isEqualTo(command);
  }

  /** Nothing in the web application can invite: its component scan finds none of these classes. */
  @Test
  void theWebApplicationDoesNotContainTheCommand() {
    var found = new ClassPathScanningCandidateComponentProvider(true)
        .findCandidateComponents(BackendApplication.class.getPackageName());

    assertThat(found).extracting(b -> b.getBeanClassName())
        .contains(AuthService.class.getName()) // control: the scan works
        .noneMatch(name -> name.contains("Invitation") && !name.contains("Test"));
  }
}
