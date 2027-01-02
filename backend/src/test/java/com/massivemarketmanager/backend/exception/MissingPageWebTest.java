package com.massivemarketmanager.backend.exception;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.massivemarketmanager.backend.auth.AccessTokens;
import com.massivemarketmanager.backend.auth.TokenService;
import com.massivemarketmanager.backend.config.SecurityConfig;
import com.massivemarketmanager.backend.config.SpaWebConfig;
import com.massivemarketmanager.backend.config.TimeConfig;
import com.massivemarketmanager.backend.security.JwtTokenFilter;
import java.net.URI;
import java.net.URL;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.context.PropertyPlaceholderAutoConfiguration;
import org.springframework.boot.http.converter.autoconfigure.HttpMessageConvertersAutoConfiguration;
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration;
import org.springframework.boot.security.autoconfigure.SecurityAutoConfiguration;
import org.springframework.boot.security.autoconfigure.web.servlet.SecurityFilterAutoConfiguration;
import org.springframework.boot.security.autoconfigure.web.servlet.ServletWebSecurityAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.tomcat.autoconfigure.servlet.TomcatServletWebServerAutoConfiguration;
import org.springframework.boot.webmvc.autoconfigure.DispatcherServletAutoConfiguration;
import org.springframework.boot.webmvc.autoconfigure.WebMvcAutoConfiguration;
import org.springframework.boot.webmvc.autoconfigure.error.ErrorMvcAutoConfiguration;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

/**
 * A backend without the built frontend, as in the image of the dev stack (#247). A real Tomcat with the real
 * security and application.properties: MockMvc shows neither the error body nor what is logged.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, classes = MissingPageWebTest.App.class)
@ContextConfiguration(initializers = MissingPageWebTest.WithoutThePage.class)
@TestPropertySource(
    locations = "file:src/main/resources/application.properties",
    properties = "security.jwt.secret=dGhlIHNlY3JldCBvZiB0aGUgdGVzdHMsIDMyIGJ5dGVzIQ==")
@ExtendWith(OutputCaptureExtension.class)
class MissingPageWebTest {

  @Configuration
  @ImportAutoConfiguration({PropertyPlaceholderAutoConfiguration.class, JacksonAutoConfiguration.class,
      HttpMessageConvertersAutoConfiguration.class, TomcatServletWebServerAutoConfiguration.class,
      DispatcherServletAutoConfiguration.class, WebMvcAutoConfiguration.class, ErrorMvcAutoConfiguration.class,
      SecurityAutoConfiguration.class, ServletWebSecurityAutoConfiguration.class,
      SecurityFilterAutoConfiguration.class})
  @Import({SpaWebConfig.class, GlobalExceptionHandler.class, JsonErrorConfig.class, SecurityConfig.class,
      JwtTokenFilter.class, AccessTokens.class, TimeConfig.class})
  static class App {
  }

  /** Hides the page, so that a frontend built into target/classes does not change the result. */
  static class WithoutThePage implements ApplicationContextInitializer<GenericApplicationContext> {

    @Override
    public void initialize(GenericApplicationContext context) {
      context.setClassLoader(new ClassLoader(context.getClassLoader()) {
        @Override
        public URL getResource(String name) {
          return name.equals("static/index.html") ? null : super.getResource(name);
        }
      });
    }
  }

  @LocalServerPort int port;
  @MockitoBean TokenService tokenService;

  private HttpResponse<String> get(String path, String accept) throws Exception {
    var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
        .timeout(Duration.ofSeconds(9)).header("Accept", accept).build();
    try (var client = HttpClient.newHttpClient()) {
      return client.send(request, HttpResponse.BodyHandlers.ofString());
    }
  }

  /** Also a control: the handler of SpaWebConfig is in use. The first request makes Spring log that it starts. */
  @BeforeEach
  void aFileThatExistsIsServed() throws Exception {
    var answer = get("/page-for-tests.html", "text/html");

    assertThat(answer.statusCode()).isEqualTo(200);
    assertThat(answer.headers().allValues("Cache-Control")).containsExactly("no-cache");
  }

  @ParameterizedTest
  @ValueSource(strings = {"/", "/index.html", "/auth/verify", "/unknown", "/assets/unknown.js"})
  void anUnknownPathIsAnswered404AndNotLogged(String path, CapturedOutput output) throws Exception {
    int logged = output.getAll().length();

    for (String accept : List.of("text/html", "application/json")) {
      var answer = get(path, accept);

      assertThat(answer.statusCode()).as(accept).isEqualTo(404);
      Map<String, Object> body = new ObjectMapper().readValue(answer.body(), new TypeReference<>() {});
      assertThat(body).as(accept).containsOnlyKeys("timestamp", "status", "error")
          .containsEntry("status", 404).containsEntry("error", "Not Found");
    }
    assertThat(output.getAll().substring(logged)).isEmpty();
  }

  @Test
  void anUnknownPathOfTheApiStillNeedsAToken(CapturedOutput output) throws Exception {
    int logged = output.getAll().length();

    assertThat(get("/api/unknown", "application/json").statusCode()).isEqualTo(401);

    assertThat(output.getAll().substring(logged)).isEmpty();
  }
}
