package com.massivemarketmanager.backend.exception;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.massivemarketmanager.backend.auth.PasswordHashingBusyException;
import com.massivemarketmanager.backend.auth.SignUpByInvitationException;
import com.massivemarketmanager.backend.auth.SignUpClosedException;
import com.massivemarketmanager.backend.limits.TooManyAttemptsException;
import com.massivemarketmanager.backend.security.RequestBodySizeFilter;
import jakarta.security.auth.message.AuthException;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.ConversionNotSupportedException;
import org.springframework.beans.TypeMismatchException;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.context.PropertyPlaceholderAutoConfiguration;
import org.springframework.boot.http.converter.autoconfigure.HttpMessageConvertersAutoConfiguration;
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.tomcat.autoconfigure.servlet.TomcatServletWebServerAutoConfiguration;
import org.springframework.boot.webmvc.autoconfigure.DispatcherServletAutoConfiguration;
import org.springframework.boot.webmvc.autoconfigure.WebMvcAutoConfiguration;
import org.springframework.boot.webmvc.autoconfigure.error.ErrorMvcAutoConfiguration;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.test.context.TestPropertySource;
import org.springframework.validation.BindException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

/**
 * Errors are answered as JSON whatever the request accepts, and only errors of the server are logged
 * (#310). A real Tomcat with the real application.properties: MockMvc does not dispatch to /error.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, classes = ErrorAnswersWebTest.App.class)
@TestPropertySource(locations = "file:src/main/resources/application.properties")
@ExtendWith(OutputCaptureExtension.class)
class ErrorAnswersWebTest {

  @Configuration
  @ImportAutoConfiguration({PropertyPlaceholderAutoConfiguration.class, JacksonAutoConfiguration.class,
      HttpMessageConvertersAutoConfiguration.class, TomcatServletWebServerAutoConfiguration.class,
      DispatcherServletAutoConfiguration.class, WebMvcAutoConfiguration.class, ErrorMvcAutoConfiguration.class})
  @Import({GlobalExceptionHandler.class, JsonErrorConfig.class, RequestBodySizeFilter.class})
  static class App {
    @RestController
    static class Endpoints {
      @GetMapping("/ping")
      Map<String, String> ping() {
        return Map.of("answer", "pong");
      }

      @GetMapping("/fails")
      void fails() throws Exception {
        throw failure;
      }

      @GetMapping("/parameter")
      void parameter(@RequestParam String needed) {
      }

      @PostMapping("/body")
      void body(@RequestBody Map<String, String> body) {
      }

      @GetMapping("/send-error")
      void sendError(HttpServletResponse response) throws IOException {
        response.sendError(413);
      }

      /** A mistake of ours that Spring itself answers with 500. */
      @GetMapping("/wrong-mapping")
      void wrongMapping(@PathVariable String absent) {
      }
    }
  }

  /** What /fails throws. */
  private static volatile Exception failure;

  /** An exception with the answer it usually gets; the error is what the body says. */
  record Handled(Exception exception, int status, String error, String retryAfter) {
    @Override
    public String toString() {
      return status + " " + error;
    }
  }

  static List<Handled> handled() {
    var signUpClosed = mock(SignUpClosedException.class); // not to be created outside its package
    when(signUpClosed.retryAfterSeconds()).thenReturn(9L);
    return List.of(
        new Handled(new AuthException("INVALID_CREDENTIALS"), 401, "INVALID_CREDENTIALS", null),
        new Handled(new AuthException("REFRESH_TOKEN_ALREADY_EXCHANGED"), 409, "REFRESH_TOKEN_ALREADY_EXCHANGED", null),
        new Handled(new AuthException("TOKEN_INVALID"), 400, "TOKEN_INVALID", null),
        new Handled(new TooManyAttemptsException(Duration.ofSeconds(7)), 429, "TOO_MANY_ATTEMPTS", "7"),
        new Handled(signUpClosed, 503, "SIGN_UP_CLOSED", "9"),
        new Handled(mock(SignUpByInvitationException.class), 403, "SIGN_UP_BY_INVITATION", null),
        new Handled(mock(PasswordHashingBusyException.class), 503, "SERVER_BUSY", "2"),
        new Handled(new BindException(new Object(), "request"), 400, "Bad Request", null),
        new Handled(mock(HttpMessageNotReadableException.class), 400, "Bad Request", null),
        new Handled(mock(HandlerMethodValidationException.class), 400, "Bad Request", null),
        new Handled(mock(MethodArgumentTypeMismatchException.class), 400, "Bad Request", null));
  }

  @LocalServerPort int port;

  /** Without a body: RequestBodySizeFilter would refuse this type. Each value of accept is a header line of its own. */
  private HttpResponse<String> send(String method, String path, String... accept) throws Exception {
    var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
        .timeout(Duration.ofSeconds(9)).header("Content-Type", "application/xml")
        .method(method, HttpRequest.BodyPublishers.noBody());
    for (String line : accept) {
      request.header("Accept", line);
    }
    try (var client = HttpClient.newHttpClient()) {
      return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
  }

  /** All different: Spring counts equal ones only once. */
  private static String entries(int number) {
    return IntStream.range(0, number).mapToObj(i -> "*/*;q=0." + (10 + i)).collect(Collectors.joining(","));
  }

  private static Map<String, Object> json(HttpResponse<String> answer) throws Exception {
    assertThat(answer.headers().allValues("Content-Type")).containsExactly("application/json");
    return new ObjectMapper().readValue(answer.body(), new TypeReference<>() {});
  }

  private static void assertErrorPage(HttpResponse<String> answer, int status, String error) throws Exception {
    assertThat(answer.statusCode()).isEqualTo(status);
    assertThat(json(answer)).containsOnlyKeys("timestamp", "status", "error")
        .containsEntry("status", status).containsEntry("error", error);
  }

  /** The first request makes Spring log that it starts. */
  @BeforeEach
  void started() throws Exception {
    assertThat(send("GET", "/ping", "application/json").statusCode()).isEqualTo(200);
  }

  @ParameterizedTest
  @MethodSource("handled")
  void everyHandlerAnswersAsUsualWhateverIsAccepted(Handled expected, CapturedOutput output) throws Exception {
    failure = expected.exception();
    int logged = output.getAll().length();

    for (String accept : List.of("application/json", "*/*", "image/png", "text/html", "nonsense", entries(17))) {
      var answer = send("GET", "/fails", accept);

      assertThat(answer.statusCode()).as(accept).isEqualTo(expected.status());
      assertThat(json(answer)).as(accept).containsEntry("error", expected.error());
      assertThat(answer.headers().firstValue("Retry-After").orElse(null)).as(accept).isEqualTo(expected.retryAfter());
    }
    assertThat(output.getAll().substring(logged)).isEmpty();
  }

  /** A new handler must be added to the list above. */
  @Test
  void noHandlerIsMissingAbove() {
    var types = Arrays.stream(GlobalExceptionHandler.class.getDeclaredMethods())
        .map(method -> method.getAnnotation(ExceptionHandler.class))
        .flatMap(handler -> handler == null ? Stream.empty() : Arrays.stream(handler.value())).toList();

    assertThat(types).isNotEmpty().allSatisfy(type ->
        assertThat(handled()).anyMatch(handled -> type.isInstance(handled.exception())));
  }

  @ParameterizedTest
  @CsvSource({
      "POST, /ping, 405, Method Not Allowed",
      "POST, /body, 415, Unsupported Media Type",
      "GET, /parameter, 400, Bad Request",
      "GET, /nothing-here, 404, Not Found",
      "GET, /x/WEB-INF/y, 404, Not Found",
      "GET, /http:/example.com, 404, Not Found",
      "GET, /url:x, 404, Not Found",
      "GET, /send-error, 413, Content Too Large"})
  void otherErrorsOfTheClientAreJsonAndNotLogged(String method, String path, int status, String error,
      CapturedOutput output) throws Exception {
    int logged = output.getAll().length();

    for (String accept : List.of("application/json", "*/*", "image/png", "text/html", "nonsense")) {
      var answer = send(method, path, accept);

      assertErrorPage(answer, status, error);
      assertThat(answer.headers().firstValue("Allow").orElse("")).as(accept).isEqualTo(status == 405 ? "GET" : "");
    }
    assertThat(output.getAll().substring(logged)).isEmpty();
  }

  @Test
  void aPageIsServedWithoutALogLineWhateverIsAccepted(CapturedOutput output) throws Exception {
    int logged = output.getAll().length();

    assertThat(send("GET", "/page-for-tests.html", "nonsense").statusCode()).isEqualTo(200);

    assertThat(output.getAll().substring(logged)).isEmpty();
  }

  /** Only errors ignore what the request accepts. */
  @ParameterizedTest
  @ValueSource(strings = {"image/png", "nonsense"})
  void anOrdinaryAnswerNobodyAcceptsIs406(String accept, CapturedOutput output) throws Exception {
    int logged = output.getAll().length();

    assertErrorPage(send("GET", "/ping", accept), 406, "Not Acceptable");

    assertThat(output.getAll().substring(logged)).isEmpty();
  }

  /** The longest list still works with every type we can write; a new converter may need a lower limit. */
  @Test
  void anOrdinaryAnswerAllowsSixteenAcceptedTypes(CapturedOutput output) throws Exception {
    int logged = output.getAll().length();

    assertThat(json(send("GET", "/ping", entries(16)))).containsEntry("answer", "pong");
    assertThat(json(send("GET", "/ping", "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,"
        + "image/apng,*/*;q=0.8,application/signed-exchange;v=b3;q=0.7"))).containsEntry("answer", "pong");
    for (int number : new int[] {17, 50, 60}) {
      assertErrorPage(send("GET", "/ping", entries(number)), 406, "Not Acceptable");
    }
    assertErrorPage(send("GET", "/ping", entries(8), entries(9)), 406, "Not Acceptable");

    assertThat(output.getAll().substring(logged)).isEmpty();
  }

  @ParameterizedTest
  @ValueSource(strings = {"application/json", "image/png", "text/html", "nonsense"})
  void anUnexpectedErrorIsLoggedWithItsStackTrace(String accept, CapturedOutput output) throws Exception {
    failure = new IllegalStateException("a mistake of ours");
    int logged = output.getAll().length();

    assertErrorPage(send("GET", "/fails", accept), 500, "Internal Server Error");

    assertThat(output.getAll().substring(logged)).contains("ERROR", "IllegalStateException: a mistake of ours",
        "\tat " + ErrorAnswersWebTest.class.getName()); // where it was created
  }

  @Test
  void anErrorOfTheServerThatSpringAnswersIsLogged(CapturedOutput output) throws Exception {
    int logged = output.getAll().length();

    assertErrorPage(send("GET", "/wrong-mapping", "text/html"), 500, "Internal Server Error");

    assertThat(output.getAll().substring(logged)).contains("WARN", "DefaultHandlerExceptionResolver", "MissingPathVariable");
  }

  /** Spring answers it, not GlobalExceptionHandler, and its warning would quote the value. */
  @ParameterizedTest
  @ValueSource(strings = {"application/json", "image/png", "text/html", "nonsense"})
  void aValueOfTheWrongTypeIsNotLogged(String accept, CapturedOutput output) throws Exception {
    String value = "value-of-the-request";
    failure = new TypeMismatchException(value, Integer.class, new NumberFormatException(value));
    int logged = output.getAll().length();

    assertErrorPage(send("GET", "/fails", accept), 400, "Bad Request");

    assertThat(output.getAll().substring(logged)).isEmpty();
  }

  /** A subclass of the one above, but no value of a client can cause it: a converter is missing. */
  @Test
  void aMissingConverterIsAnErrorOfTheServerAndLogged(CapturedOutput output) throws Exception {
    failure = new ConversionNotSupportedException("value", Integer.class, new IllegalStateException("no converter"));
    int logged = output.getAll().length();

    assertErrorPage(send("GET", "/fails", "text/html"), 500, "Internal Server Error");

    assertThat(output.getAll().substring(logged)).contains("WARN", "DefaultHandlerExceptionResolver",
        "ConversionNotSupportedException");
  }

  /** Not after an error, but opened like a page. */
  @Test
  void theErrorPathItselfIsJson() throws Exception {
    assertThat(json(send("GET", "/error", "text/html"))).containsOnlyKeys("timestamp", "status", "error");
  }
}
