package com.massivemarketmanager.backend.limits;

import static org.assertj.core.api.Assertions.assertThat;

import com.massivemarketmanager.backend.config.TimeConfig;
import com.massivemarketmanager.backend.security.SecurityLog;
import com.massivemarketmanager.backend.security.SecurityLogLines;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.context.PropertyPlaceholderAutoConfiguration;
import org.springframework.boot.http.converter.autoconfigure.HttpMessageConvertersAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.tomcat.autoconfigure.servlet.TomcatServletWebServerAutoConfiguration;
import org.springframework.boot.webmvc.autoconfigure.DispatcherServletAutoConfiguration;
import org.springframework.boot.webmvc.autoconfigure.WebMvcAutoConfiguration;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Whom the application believes about the client address: a real Tomcat with the settings of the real
 * application.properties. All limits per client stand or fall with this.
 */
class TrustedProxyTest {

  @Configuration
  @ImportAutoConfiguration({PropertyPlaceholderAutoConfiguration.class, TomcatServletWebServerAutoConfiguration.class,
      DispatcherServletAutoConfiguration.class, WebMvcAutoConfiguration.class, HttpMessageConvertersAutoConfiguration.class})
  @Import({App.Echo.class, TimeConfig.class, SecurityLog.class})
  static class App {
    @RestController
    static class Echo {
      @Autowired SecurityLog securityLog;

      @GetMapping("/event")
      void event(HttpServletRequest request) {
        securityLog.success(SecurityLog.Event.SIGN_IN, 7L, 70L, request);
      }

      @GetMapping("/who")
      String who(HttpServletRequest request) {
        return ClientAddress.of(request) + " via " + request.getServerName() + (request.getServerPort() == request.getLocalPort() ? "" : ":" + request.getServerPort());
      }
    }
  }

  private static String who(int port, String... headers) throws Exception {
    return get(port, "/who", headers);
  }

  private static String signInLine(String client) {
    return "event=SIGN_IN outcome=SUCCESS reason=- user=7 session=70 client=" + client + " count=1";
  }

  private static String get(int port, String path, String... headers) throws Exception {
    try (var client = HttpClient.newHttpClient()) {
      var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path));
      if (headers.length > 0) {
        request.headers(headers);
      }
      return client.send(request.build(), HttpResponse.BodyHandlers.ofString()).body();
    }
  }

  @Nested
  @SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, classes = App.class)
  @TestPropertySource(locations = "file:src/main/resources/application.properties",
      properties = "APP_TRUSTED_PROXY=127.0.0.1/32")
  class FromTheProxy {
    @LocalServerPort int port;
    @RegisterExtension final SecurityLogLines lines = new SecurityLogLines();

    /** #171: also here only what the proxy itself has added. */
    @Test
    void theLogOfSecurityEventsNamesTheReportedAddress() throws Exception {
      get(port, "/event", "X-Forwarded-For", "198.51.100.1, 203.0.113.7");

      assertThat(lines.withoutTime()).containsExactly(signInLine("203.0.113.7"));
    }

    @Test
    void theReportedAddressCounts() throws Exception {
      assertThat(who(port, "X-Forwarded-For", "203.0.113.7")).isEqualTo("203.0.113.7 via 127.0.0.1");
    }

    /** If the proxy appends instead of overwriting: only the last entry comes from the proxy. */
    @Test
    void whatTheClientWroteItselfDoesNotCount() throws Exception {
      assertThat(who(port, "X-Forwarded-For", "198.51.100.1, 203.0.113.7")).startsWith("203.0.113.7 ");
      assertThat(who(port, "X-Forwarded-For", "198.51.100.1", "X-Forwarded-For", "203.0.113.7")).startsWith("203.0.113.7 ");
      assertThat(who(port, "X-Real-IP", "198.51.100.1", "Forwarded", "for=198.51.100.1")).startsWith("unknown ");
    }

    @Test
    void aMissingOrUnreadableAddressIsUnknown() throws Exception {
      assertThat(who(port)).startsWith("unknown ");
      assertThat(who(port, "X-Forwarded-For", "nonsense")).startsWith("unknown ");
      assertThat(who(port, "X-Forwarded-For", "10.0.0.5")).startsWith("unknown ");
    }

    @Test
    void aClientCannotChooseHostNameOrPort() throws Exception {
      // Tomcat looks at the port only if the protocol is given as well.
      assertThat(who(port, "X-Forwarded-For", "203.0.113.7", "X-Forwarded-Proto", "https",
          "X-Forwarded-Host", "evil.example", "X-Forwarded-Port", "4711"))
          .isEqualTo("203.0.113.7 via 127.0.0.1:443");
    }
  }

  @Nested
  @SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, classes = App.class)
  @TestPropertySource(locations = "file:src/main/resources/application.properties",
      properties = "APP_TRUSTED_PROXY=10.231.7.1/32")
  class FromAnyoneElse {
    @LocalServerPort int port;
    @RegisterExtension final SecurityLogLines lines = new SecurityLogLines();

    @Test
    void nobodyCanPutAnotherAddressIntoTheLogOfSecurityEvents() throws Exception {
      get(port, "/event", "X-Forwarded-For", "203.0.113.7", "X-Real-IP", "203.0.113.7", "Forwarded", "for=203.0.113.7");

      assertThat(lines.withoutTime()).containsExactly(signInLine("unknown"));
    }

    @Test
    void theHeaderIsIgnored() throws Exception {
      assertThat(who(port, "X-Forwarded-For", "203.0.113.7")).startsWith("unknown ");
    }
  }
}
