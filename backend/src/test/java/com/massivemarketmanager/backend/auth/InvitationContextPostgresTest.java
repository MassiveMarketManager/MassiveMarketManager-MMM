package com.massivemarketmanager.backend.auth;

import static org.assertj.core.api.Assertions.assertThat;

import com.massivemarketmanager.backend.PostgresContainers;
import com.massivemarketmanager.backend.PostgresTestDatabase;
import com.massivemarketmanager.backend.encryption.CryptoService;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.logging.LogLevel;
import org.springframework.boot.logging.LoggingSystem;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.context.WebApplicationContext;

/**
 * The invitation command with its real Spring context and settings (invitations.properties). Only the
 * data source is passed in, as compose.yaml does; no other secret exists here.
 */
@ExtendWith(OutputCaptureExtension.class)
class InvitationContextPostgresTest extends PostgresTestDatabase {

  private final ByteArrayOutputStream out = new ByteArrayOutputStream();
  private final ByteArrayOutputStream err = new ByteArrayOutputStream();

  /** The command switches logging off, for the whole JVM: other test classes need it. */
  @AfterEach
  void logAgain() {
    LoggingSystem.get(getClass().getClassLoader()).setLogLevel(LoggingSystem.ROOT_LOGGER_NAME, LogLevel.INFO);
  }

  private static String[] database(String url, String password) {
    return new String[] {"--spring.datasource.url=" + url, "--spring.datasource.username=" + username(),
        "--spring.datasource.password=" + password};
  }

  private int invite(String email, String[] settings) {
    return new InvitationCommand(new ByteArrayInputStream((email + "\nyes\n").getBytes(StandardCharsets.UTF_8)),
        new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8),
        work -> InvitationContext.run(work, settings)).execute("invitations", "invite");
  }

  private String explanation() {
    return err.toString(StandardCharsets.UTF_8);
  }

  @Test
  void invitesFromTheAddressToTheQueuedMail() throws Exception {
    String email = "command-" + System.nanoTime() + "@example.com";

    assertThat(invite(email, database(jdbcUrl(), password()))).as(explanation()).isEqualTo(InvitationCommand.DONE);

    try (Connection c = connect(jdbcUrl()); var query = c.prepareStatement(
        "select count(*) from auth_mail_outbox m join email_verification_tokens t on t.id = m.token_id "
            + "join security_events e on e.user_id = t.user_id where m.recipient = ? and m.kind = 'INVITATION_LINK' "
            + "and t.purpose = 'INVITATION' and e.event = 'INVITED'")) {
      query.setString(1, email);
      var rows = query.executeQuery();
      rows.next();
      assertThat(rows.getInt(1)).isEqualTo(1);
    }
    // Still queued a moment later: nothing in this process sends mails.
    try (Connection c = connect(jdbcUrl()); var delete = c.prepareStatement("delete from auth_mail_outbox where recipient = ?")) {
      delete.setString(1, email);
      assertThat(delete.executeUpdate()).isEqualTo(1);
    }
  }

  @Test
  void hasNoWebServerNoScheduledJobsAndNoneOfTheOtherParts() {
    try (var context = InvitationContext.start(database(jdbcUrl(), password()))) {
      assertThat(context).isNotInstanceOf(WebApplicationContext.class);
      assertThat(context.getBean(InvitationService.class)).isNotNull();
      for (Class<?> part : new Class<?>[] {ScheduledAnnotationBeanPostProcessor.class, AuthMailWorker.class,
          VerificationService.class, AuthService.class, AuthController.class, TokenService.class, JavaMailSender.class,
          CryptoService.class, PasswordEncoder.class, PwnedPasswords.class}) {
        assertThat(context.getBeanNamesForType(part)).as(part.getSimpleName()).isEmpty();
      }
      // Without this, a unique violation quotes the address in its message.
      assertThat(context.getEnvironment()
          .getProperty("spring.datasource.hikari.data-source-properties.logServerErrorDetail")).isEqualTo("false");
      assertThat(context.getEnvironment().getProperty("spring.jpa.hibernate.ddl-auto")).isEqualTo("validate");
    }
  }

  /** The application was not updated yet, so V7 is missing. */
  @Test
  void aSchemaThatDoesNotFitIsExplained(CapturedOutput output) throws Exception {
    String name = "before_v7_" + System.nanoTime();
    try (Connection c = connect(jdbcUrl()); var statement = c.createStatement()) {
      statement.execute("create database " + name);
    }
    String url = jdbcUrl().replaceFirst("(//[^/]+/)[^?]+", "$1" + name);
    try (Connection c = connect(url)) {
      PostgresContainers.migrate(c, 6);
    }

    assertThat(invite("alice@example.com", database(url, password()))).isEqualTo(InvitationCommand.FAILED);

    assertThat(explanation()).startsWith("The database schema does not fit this version of the application.").hasLineCount(1);
    assertNoStackTrace(output);
  }

  @Test
  void aDatabaseThatIsNotRunningIsExplained(CapturedOutput output) throws Exception {
    int closedPort;
    try (var socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
      closedPort = socket.getLocalPort();
    }

    assertThat(invite("alice@example.com", database("jdbc:postgresql://127.0.0.1:" + closedPort + "/mmm", "x")))
        .isEqualTo(InvitationCommand.FAILED);

    assertThat(explanation()).startsWith("The database cannot be reached.").hasLineCount(1);
    assertNoStackTrace(output);
  }

  /** In compose the name "postgres" does not even resolve while the database is stopped. */
  @Test
  void aDatabaseHostThatIsUnknownIsExplained(CapturedOutput output) {
    assertThat(invite("alice@example.com", database("jdbc:postgresql://no-such-host.invalid:5432/mmm", "x")))
        .isEqualTo(InvitationCommand.FAILED);

    assertThat(explanation()).startsWith("The database cannot be reached.").hasLineCount(1);
    assertNoStackTrace(output);
  }

  @Test
  void aRefusedLoginIsExplainedWithoutThePassword(CapturedOutput output) {
    assertThat(invite("alice@example.com", database(jdbcUrl(), "a wrong password"))).isEqualTo(InvitationCommand.FAILED);

    assertThat(explanation()).startsWith("The database refused the login").doesNotContain("a wrong password");
    assertNoStackTrace(output);
  }

  private static void assertNoStackTrace(CapturedOutput output) {
    assertThat(Stream.of(output.getAll().split("\n")).filter(line -> line.startsWith("\tat ") || line.contains("Exception")
        || line.contains("APPLICATION FAILED TO START"))).isEmpty();
  }
}
