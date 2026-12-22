package com.massivemarketmanager.backend.auth;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

/** Against a local stand-in for the breach service; SHA-1("password") = 5BAA6 1E4C9B93F3F0… */
@ExtendWith(OutputCaptureExtension.class)
@Timeout(30)
class PwnedPasswordsTest {

  private static final String REST = "1E4C9B93F3F0682250B6CF8331B7EE68FD8";

  private HttpServer server;
  private final AtomicReference<HttpHandler> handler = new AtomicReference<>();
  private final AtomicReference<String> seen = new AtomicReference<>("");
  private PwnedPasswords pwned;

  @BeforeEach
  void start() throws IOException {
    server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
    server.createContext("/", exchange -> {
      seen.set(exchange.getRequestMethod() + " " + exchange.getRequestURI() + " " + exchange.getRequestHeaders().entrySet());
      handler.get().handle(exchange);
    });
    server.start();
    pwned = new PwnedPasswords("http://127.0.0.1:" + server.getAddress().getPort() + "/range/");
  }

  @AfterEach
  void stop() {
    server.stop(0);
  }

  private static void answer(HttpExchange exchange, int status, String body) throws IOException {
    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
    exchange.sendResponseHeaders(status, bytes.length);
    exchange.getResponseBody().write(bytes);
    exchange.close();
  }

  @Test
  void findsABreachedPasswordAndSendsOnlyThePrefix() {
    handler.set(e -> answer(e, 200, "0018A45C4D1DEF81644B54AB7F969B88D65:3\r\n" + REST + ":52373976\r\n"));

    assertThat(pwned.contains("password")).isTrue();
    assertThat(seen.get()).startsWith("GET /range/5BAA6 ").containsIgnoringCase("Add-Padding=[true]")
        .doesNotContain(REST).doesNotContain("password");
  }

  @Test
  void anUnlistedPasswordIsNotFound() {
    handler.set(e -> answer(e, 200, "0018A45C4D1DEF81644B54AB7F969B88D65:3\r\n"));
    assertThat(pwned.contains("password")).isFalse();
  }

  /** An outage there must not stop sign-ups; one short log line, without the request. */
  @Test
  void anUnavailableServiceCountsAsNotFoundAndLogsNoRequestData(CapturedOutput output) {
    handler.set(e -> answer(e, 503, REST + ":1"));
    assertThat(pwned.contains("password")).isFalse();
    handler.set(HttpExchange::close); // connection cut
    assertThat(pwned.contains("password")).isFalse();
    server.stop(0); // nothing listening
    assertThat(pwned.contains("password")).isFalse();

    assertThat(output.getAll()).containsOnlyOnce("Breached-password service unavailable")
        .doesNotContain("5BAA6", "\tat ");
  }

  /** A captive portal, a proxy page or a cut-off answer must not look like "not breached". */
  @ParameterizedTest
  @ValueSource(strings = {"", "<html>blocked</html>", "0018A45C4D1DEF81644B54AB7F969B88D65:3\r\n0018A4"})
  void anUnusableAnswerIsReportedAsUnavailable(String body, CapturedOutput output) {
    handler.set(e -> answer(e, 200, body));
    assertThat(pwned.contains("password")).isFalse();
    assertThat(output.getAll()).contains("Breached-password service unavailable");
  }

  @Test
  void anOversizedAnswerIsReportedAsUnavailable(CapturedOutput output) {
    handler.set(e -> answer(e, 200, "0018A45C4D1DEF81644B54AB7F969B88D65:3\r\n".repeat(40_000)));
    assertThat(pwned.contains("password")).isFalse();
    assertThat(output.getAll()).contains("Breached-password service unavailable");
  }

  @Test
  void redirectsAreNotFollowed() {
    handler.set(e -> {
      if (e.getRequestURI().getPath().startsWith("/elsewhere")) {
        answer(e, 200, REST + ":5\r\n");
      } else {
        e.getResponseHeaders().add("Location", "/elsewhere");
        answer(e, 302, "");
      }
    });
    assertThat(pwned.contains("password")).isFalse();
    assertThat(seen.get()).startsWith("GET /range/5BAA6 ");
  }

  @Test
  void aHangingServiceIsGivenUpOn() {
    handler.set(e -> {
      try {
        Thread.sleep(20_000);
      } catch (InterruptedException _) {
        Thread.currentThread().interrupt();
      }
    });
    long started = System.nanoTime();
    assertThat(pwned.contains("password")).isFalse();
    assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(5));
  }

  /** Headers in time, then a body that never ends. */
  @Test
  void aStallingBodyIsGivenUpOn() {
    handler.set(e -> {
      e.sendResponseHeaders(200, 0);
      e.getResponseBody().write("00".getBytes(StandardCharsets.US_ASCII));
      e.getResponseBody().flush();
      try {
        Thread.sleep(20_000);
      } catch (InterruptedException _) {
        Thread.currentThread().interrupt();
      }
    });
    long started = System.nanoTime();
    assertThat(pwned.contains("password")).isFalse();
    assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(5));
  }
}
