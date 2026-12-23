package com.massivemarketmanager.backend.auth;

import com.massivemarketmanager.backend.user.EmailAddresses;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.net.ConnectException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;
import org.hibernate.tool.schema.spi.SchemaManagementException;

/**
 * {@code invitations invite|revoke}: the one-shot command of the backend image (#244), started by
 * {@code ops/invitations.sh}. It asks for the address on standard input, so the address is never in
 * the arguments of a process or in the history of a shell, and connects to the database only after a
 * "yes".
 */
public final class InvitationCommand {

  /** First argument of the process; compose.yaml sets it for the service of the same name. */
  static final String NAME = "invitations";

  static final int DONE = 0;
  static final int FAILED = 1;
  static final int USAGE = 2;
  // Not 3: the JVM ends with it when it runs out of memory (ExitOnOutOfMemoryError, Dockerfile).
  static final int NOT_CONFIRMED = 4;
  static final int UNCHANGED = 5;

  private static final String USAGE_TEXT = """
      Usage: bash ops/invitations.sh invite|revoke
      The command asks for the e-mail address; never pass it as an argument.""";

  /** The connection can also be lost right after the commit. Fits both commands. */
  private static final String UNCERTAIN = "It is not certain whether anything was changed. "
      + "Repeating revoke is harmless; repeating invite may send a second invitation.";

  /** Starts what is needed, does the work, stops it again. */
  interface Runner {
    InvitationService.Outcome run(Function<InvitationService, InvitationService.Outcome> work);
  }

  private interface Action {
    InvitationService.Outcome apply(InvitationService service, String email);
  }

  private final BufferedReader in;
  private final PrintStream out;
  private final PrintStream err;
  private final Runner runner;

  InvitationCommand(InputStream in, PrintStream out, PrintStream err, Runner runner) {
    this.in = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
    this.out = out;
    this.err = err;
    this.runner = runner;
  }

  /** @return the exit code of the process */
  public static int run(String... args) {
    return new InvitationCommand(System.in, System.out, System.err, work -> InvitationContext.run(work)).execute(args);
  }

  int execute(String... args) {
    if (args.length != 2 || !NAME.equals(args[0])) {
      return usage();
    }
    try {
      return switch (args[1]) {
        case "invite" -> ask("invite", "Invite", InvitationService::invite);
        case "revoke" -> ask("revoke invitations of", "Revoke all invitations of", InvitationService::revoke);
        default -> usage();
      };
    } catch (Exception e) {
      err.println(explain(e));
      return FAILED;
    }
  }

  /** Does not repeat the arguments: one of them could be an address. */
  private int usage() {
    err.println(USAGE_TEXT);
    return USAGE;
  }

  private int ask(String what, String question, Action action) throws IOException {
    out.print("E-mail address to " + what + ": ");
    out.flush();
    String line = in.readLine();
    if (line == null) {
      return notConfirmed();
    }
    if (!EmailAddresses.isValid(line)) {
      // Not repeated either: it could contain control characters for the terminal.
      err.println("This is not an e-mail address the application accepts. Nothing was changed.");
      return USAGE;
    }
    String email = EmailAddresses.normalize(line);
    out.print(question + " " + email + " ? Type yes to confirm: ");
    out.flush();
    String answer = in.readLine();
    if (answer == null || !answer.strip().equals("yes")) {
      return notConfirmed();
    }
    return report(runner.run(service -> action.apply(service, email)));
  }

  private int notConfirmed() {
    out.println();
    out.println("Not confirmed. Nothing was changed.");
    return NOT_CONFIRMED;
  }

  private int report(InvitationService.Outcome outcome) {
    out.println(switch (outcome) {
      case INVITED -> "Invited. The running application sends the mail; its link is valid for 24 hours from then on.";
      case REVOKED -> "Revoked. No invitation of this address works any more. A mail that is being sent at "
          + "this moment may still arrive, but its link does not work.";
      case ALREADY_ACTIVE -> "Nothing changed: this address has an active account.";
      case TWO_VALID_LINKS -> "Nothing changed: this address already has two valid invitations.";
      case BLOCKED -> "Nothing changed: the account of this address is blocked.";
      case DELETED -> "Nothing changed: the account of this address is deleted.";
      case NOTHING_TO_REVOKE -> "Nothing changed: this address has no open invitation.";
      case BUSY -> "Nothing changed: a sign-up or invitation of this address is running right now. Try again.";
    });
    return switch (outcome) {
      case INVITED, REVOKED -> DONE;
      default -> UNCHANGED;
    };
  }

  /** Never contains the message of an exception: it could quote the address. */
  static String explain(Throwable failure) {
    List<Throwable> causes = new ArrayList<>();
    for (Throwable t = failure; t != null && !causes.contains(t); t = t.getCause()) {
      causes.add(t);
    }
    String sqlState = causes.stream().filter(SQLException.class::isInstance)
        .map(t -> ((SQLException) t).getSQLState()).filter(Objects::nonNull).reduce((_, last) -> last).orElse("");
    if (sqlState.startsWith("28")) {
      return "The database refused the login of the application role. Nothing was changed.";
    }
    // 08: connection failed or lost; 57P03: the server is still starting.
    if (sqlState.startsWith("08") || sqlState.equals("57P03")
        || causes.stream().anyMatch(t -> t instanceof ConnectException || t instanceof UnknownHostException)) {
      return "The database cannot be reached. Is it running? " + UNCERTAIN;
    }
    if (causes.stream().anyMatch(SchemaManagementException.class::isInstance)) {
      return "The database schema does not fit this version of the application. Nothing was changed. "
          + "Update the application first: that applies the migrations.";
    }
    return "The command failed (" + causes.getLast().getClass().getSimpleName()
        + (sqlState.isEmpty() ? "" : ", SQLState " + sqlState) + "). " + UNCERTAIN;
  }
}
