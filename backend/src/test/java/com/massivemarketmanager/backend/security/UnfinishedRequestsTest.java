package com.massivemarketmanager.backend.security;

import static org.assertj.core.api.Assertions.assertThat;

import com.massivemarketmanager.backend.exception.GlobalExceptionHandler;
import jakarta.servlet.Filter;
import jakarta.servlet.MultipartConfigElement;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.context.PropertyPlaceholderAutoConfiguration;
import org.springframework.boot.autoconfigure.task.TaskExecutionAutoConfiguration;
import org.springframework.boot.http.converter.autoconfigure.HttpMessageConvertersAutoConfiguration;
import org.springframework.boot.servlet.autoconfigure.MultipartAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.tomcat.TomcatWebServer;
import org.springframework.boot.tomcat.autoconfigure.servlet.TomcatServletWebServerAutoConfiguration;
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext;
import org.springframework.boot.webmvc.autoconfigure.DispatcherServletAutoConfiguration;
import org.springframework.boot.webmvc.autoconfigure.WebMvcAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * Clients that open a request and never finish it must not stop the others. A real Tomcat with the
 * settings of the real application.properties; the pool of platform threads is small, so without
 * virtual threads a few connections are enough to make this test fail.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, classes = UnfinishedRequestsTest.App.class)
@TestPropertySource(
    locations = "file:src/main/resources/application.properties",
    properties = {"spring.config.import=", "spring.cloud.vault.enabled=false", "server.tomcat.threads.max=10"})
@Timeout(60)
@ExtendWith(OutputCaptureExtension.class)
class UnfinishedRequestsTest {

  @Configuration
  @ImportAutoConfiguration({PropertyPlaceholderAutoConfiguration.class, TaskExecutionAutoConfiguration.class,
      TomcatServletWebServerAutoConfiguration.class, DispatcherServletAutoConfiguration.class,
      WebMvcAutoConfiguration.class, HttpMessageConvertersAutoConfiguration.class,
      MultipartAutoConfiguration.class})
  @Import({RequestBodySizeFilter.class, GlobalExceptionHandler.class})
  static class App {
    @RestController
    static class Endpoints {
      @GetMapping("/ping")
      String ping() {
        return "pong";
      }

      @PostMapping("/reads")
      String reads(@RequestBody String body) {
        return body;
      }
    }

    /** Refuses without looking at the body, like authentication or a rate limit. */
    @Bean
    Filter refusing() {
      return (request, response, chain) -> {
        if (((HttpServletRequest) request).getRequestURI().equals("/refused")) {
          ((HttpServletResponse) response).setStatus(401);
        } else {
          chain.doFilter(request, response);
        }
      };
    }
  }

  @LocalServerPort int port;
  private final List<Socket> sockets = new ArrayList<>();

  private Socket unfinishedRequest(String path) throws IOException {
    var socket = new Socket(InetAddress.getLoopbackAddress(), port);
    sockets.add(socket);
    socket.getOutputStream().write(("POST " + path + " HTTP/1.1\r\nHost: localhost\r\nContent-Type: application/json\r\n"
        + "Content-Length: 200\r\n\r\nonly the beginning").getBytes(StandardCharsets.US_ASCII));
    socket.getOutputStream().flush();
    return socket;
  }

  @AfterEach
  void close() throws IOException {
    for (Socket socket : sockets) {
      socket.close();
    }
  }

  @Test
  void othersAreServedWhileManyRequestsStayUnfinishedAndThoseAreDropped(CapturedOutput output) throws Exception {
    long started = System.nanoTime();
    for (int i = 0; i < 60; i++) {
      unfinishedRequest("/reads");
    }
    Thread.sleep(500);

    try (var client = HttpClient.newHttpClient()) {
      var ping = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/ping")).timeout(Duration.ofSeconds(2)).build();
      for (int i = 0; i < 10; i++) {
        assertThat(client.send(ping, HttpResponse.BodyHandlers.ofString()).body()).isEqualTo("pong");
      }
    }
    for (Socket socket : sockets) { // server.tomcat.connection-timeout
      socket.setSoTimeout(9_000);
      socket.getInputStream().readAllBytes(); // returns when the server closes the connection
    }
    assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(12));
    // Anyone can cause this, so it must not fill the log.
    assertThat(output.getAll()).doesNotContain("Failure in @ExceptionHandler", "IllegalStateException", "Timeout");
  }

  /** The answer is sent and the connection closed at once; the rest of the body is not awaited. */
  @Test
  void aRefusedRequestIsClosedWithoutWaitingForItsBody() throws Exception {
    long started = System.nanoTime();
    var socket = unfinishedRequest("/refused");
    socket.setSoTimeout(9_000);

    String answer = new String(socket.getInputStream().readAllBytes(), StandardCharsets.US_ASCII);

    assertThat(answer).startsWith("HTTP/1.1 401");
    assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(3));
  }

  /** With virtual threads this is what keeps the number of open requests, and so the heap, bounded. */
  @Test
  void theNumberOfConnectionsFitsTheHeap(@Autowired ServletWebServerApplicationContext context) {
    var tomcat = ((TomcatWebServer) context.getWebServer()).getTomcat();
    assertThat(tomcat.getConnector().getProperty("maxConnections")).hasToString("1500");
    assertThat(context.getBeansOfType(MultipartConfigElement.class)).as("uploads").isEmpty();
  }
}
