package com.massivemarketmanager.backend.config;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.mail.autoconfigure.MailSenderAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.core.io.support.ResourcePropertySource;
import org.springframework.mail.MailSendException;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSenderImpl;

/**
 * Mail leaves the backend only encrypted: with the real src/main/resources/application.properties, against
 * an SMTP server that offers a login but no STARTTLS.
 */
class MailEncryptionTest {

  private static final int TIMEOUT_MS = 10_000;

  private static final String LOGIN = "AUTH PLAIN "
      + Base64.getEncoder().encodeToString("test-user\0test-user\0test-password".getBytes(US_ASCII));

  private record Attempt(Throwable failure, List<String> received) {}

  @Test
  void nothingIsSentToAServerWithoutStartTls() throws Exception {
    Attempt attempt = send(Map.of());

    assertThat(attempt.received()).isNotEmpty().allMatch(line -> line.startsWith("EHLO ") || line.equals("QUIT"));
    assertThat(attempt.failure()).isInstanceOf(MailSendException.class);
  }

  /** Control: only "required" keeps the mail back, not the server of this test. With the variable of compose.yaml. */
  @Test
  void theSameServerGetsEverythingIfTlsIsNotRequired() throws Exception {
    Attempt attempt = send(Map.of("SPRING_MAIL_PROPERTIES_MAIL_SMTP_STARTTLS_REQUIRED", "false"));

    assertThat(attempt.failure()).isNull();
    assertThat(attempt.received()).contains(LOGIN, "RCPT TO:<alice@example.com>", "test-content");
  }

  /** Only the setting: this test does not try a certificate for another host. */
  @Test
  void theCheckOfTheNameInTheCertificateIsSwitchedOn() {
    mail(25, Map.of()).run(c -> assertThat(c.getBean(JavaMailSenderImpl.class).getJavaMailProperties())
        .containsEntry("mail.smtp.ssl.checkserveridentity", "true"));
  }

  private static ApplicationContextRunner mail(int port, Map<String, Object> variables) {
    var environment = new HashMap<String, Object>(variables);
    environment.putAll(Map.of("SPRING_MAIL_HOST", "127.0.0.1", "SPRING_MAIL_PORT", port,
        "SPRING_MAIL_USERNAME", "test-user", "SPRING_MAIL_PASSWORD", "test-password"));
    return new ApplicationContextRunner()
        .withConfiguration(AutoConfigurations.of(MailSenderAutoConfiguration.class))
        .withInitializer(c -> {
          var sources = c.getEnvironment().getPropertySources();
          sources.addFirst(new SystemEnvironmentPropertySource("test-systemEnvironment", environment));
          try {
            sources.addLast(new ResourcePropertySource("file:src/main/resources/application.properties"));
          } catch (IOException e) {
            throw new UncheckedIOException(e);
          }
        });
  }

  private static Attempt send(Map<String, Object> variables) throws Exception {
    var message = new SimpleMailMessage();
    message.setFrom("no-reply@example.com");
    message.setTo("alice@example.com");
    message.setText("test-content");

    var failure = new Throwable[1];
    try (var server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
        var thread = Executors.newSingleThreadExecutor()) {
      server.setSoTimeout(TIMEOUT_MS); // ends the thread, and with it the test, if nobody connects
      var received = thread.submit(() -> receive(server));
      mail(server.getLocalPort(), variables).run(c -> {
        var sender = c.getBean(JavaMailSenderImpl.class);
        failure[0] = catchThrowable(() -> sender.send(message));
      });
      return new Attempt(failure[0], received.get(2 * TIMEOUT_MS, TimeUnit.MILLISECONDS));
    }
  }

  /** @return every line of the client, until it closes the connection */
  private static List<String> receive(ServerSocket server) throws IOException {
    var received = new ArrayList<String>();
    try (var client = server.accept();
        var in = new BufferedReader(new InputStreamReader(client.getInputStream(), US_ASCII));
        var out = client.getOutputStream()) {
      client.setSoTimeout(TIMEOUT_MS);
      out.write("220 test\r\n".getBytes(US_ASCII));
      boolean content = false;
      for (String line = in.readLine(); line != null; line = in.readLine()) {
        received.add(line);
        if (content && !line.equals(".")) {
          continue;
        }
        content = line.equals("DATA");
        String answer = switch (line.split(" ")[0]) {
          case "EHLO" -> "250-test\r\n250 AUTH PLAIN";
          case "AUTH" -> "235 ok";
          case "DATA" -> "354 go on";
          case "QUIT" -> "221 bye";
          default -> "250 ok";
        };
        out.write((answer + "\r\n").getBytes(US_ASCII));
      }
    }
    return received;
  }
}
