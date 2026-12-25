package com.massivemarketmanager.backend.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.massivemarketmanager.backend.auth.AccessTokens;
import com.massivemarketmanager.backend.auth.AuthController;
import com.massivemarketmanager.backend.auth.AuthService;
import com.massivemarketmanager.backend.auth.RefreshTokenSigner;
import com.massivemarketmanager.backend.auth.TokenService;
import com.massivemarketmanager.backend.auth.VerificationService;
import com.massivemarketmanager.backend.user.CurrentUserService;
import jakarta.servlet.RequestDispatcher;
import java.util.Map;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springdoc.core.configuration.SpringDocConfiguration;
import org.springdoc.core.properties.SpringDocConfigProperties;
import org.springdoc.core.properties.SwaggerUiConfigProperties;
import org.springdoc.core.properties.SwaggerUiOAuthProperties;
import org.springdoc.webmvc.core.configuration.SpringDocWebMvcConfiguration;
import org.springdoc.webmvc.ui.SwaggerConfig;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.security.autoconfigure.SecurityAutoConfiguration;
import org.springframework.boot.security.autoconfigure.web.servlet.SecurityFilterAutoConfiguration;
import org.springframework.boot.security.autoconfigure.web.servlet.ServletWebSecurityAutoConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Checks the web settings of the real src/main/resources/application.properties (the test
 * resources file would otherwise shadow it): no API docs, minimal error bodies, 401 without a
 * token. Guards against settings that silently stop working, e.g. renamed property keys.
 */
@WebMvcTest(controllers = AuthController.class)
@Import({SecurityConfig.class, AccessTokens.class, RefreshTokenSigner.class, com.massivemarketmanager.backend.limits.Limiter.class, com.massivemarketmanager.backend.limits.KnownDevices.class, TimeConfig.class})
// Spring Security and springdoc are not part of the @WebMvcTest slice in Spring Boot 4.
@ImportAutoConfiguration({
    SecurityAutoConfiguration.class, ServletWebSecurityAutoConfiguration.class,
    SecurityFilterAutoConfiguration.class,
    SpringDocConfiguration.class, SpringDocConfigProperties.class, SpringDocWebMvcConfiguration.class,
    SwaggerConfig.class, SwaggerUiConfigProperties.class, SwaggerUiOAuthProperties.class})
@TestPropertySource(
    locations = "file:src/main/resources/application.properties",
    properties = "security.jwt.secret=dGhlIHNlY3JldCBvZiB0aGUgdGVzdHMsIDMyIGJ5dGVzIQ==")
class ProductionWebSettingsTest {

  @Autowired
  MockMvc mvc;

  @MockitoBean AuthService authService;
  @MockitoBean VerificationService verificationService;
  @MockitoBean CurrentUserService currentUserService;
  @MockitoBean TokenService tokenService;

  @Test
  void apiDocsAndSwaggerUiAreNotServed() throws Exception {
    for (String path : new String[] {
        "/v3/api-docs", "/v3/api-docs.yaml", "/v3/api-docs/swagger-config",
        "/swagger-ui/index.html", "/swagger-ui.html"}) {
      int code = mvc.perform(get(path)).andReturn().getResponse().getStatus();
      assertThat(code).as(path).isEqualTo(404);
    }
  }

  @Test
  void webjarsAreNotServed() throws Exception {
    int code = mvc.perform(get("/webjars/swagger-ui/index.html")).andReturn().getResponse().getStatus();
    assertThat(code).isIn(401, 403);
  }

  @Test
  void errorBodyHasOnlyTimestampStatusAndError() throws Exception {
    String body = mvc.perform(get("/error")
            .requestAttr(RequestDispatcher.ERROR_STATUS_CODE, 500)
            .requestAttr(RequestDispatcher.ERROR_REQUEST_URI, "/api/internal/path")
            .requestAttr(RequestDispatcher.ERROR_EXCEPTION,
                new IllegalStateException("SELECT secret FROM internal_table")))
        .andReturn().getResponse().getContentAsString();

    Map<String, Object> json = new ObjectMapper().readValue(body, new TypeReference<>() {});
    assertThat(json.keySet()).containsExactlyInAnyOrder("timestamp", "status", "error");
    assertThat(body).doesNotContain("secret", "IllegalStateException", "/api/internal/path");
  }

  @Test
  void requestsWithoutATokenGet401() throws Exception {
    mvc.perform(get("/api/auth/me")).andExpect(status().isUnauthorized());
    mvc.perform(get("/api/dashboard/stats")).andExpect(status().isUnauthorized());
  }

  /** #244: as shipped, nobody can create an account through the API. */
  @Test
  void publicSignUpIsClosed() throws Exception {
    var response = mvc.perform(post("/api/auth/sign-up").contentType(MediaType.APPLICATION_JSON)
        .content("{\"email\":\"alice@example.com\"}")).andReturn().getResponse();

    assertThat(response.getStatus()).isEqualTo(403);
    assertThat(response.getContentAsString()).isEqualTo("{\"error\":\"SIGN_UP_BY_INVITATION\"}");
    verifyNoInteractions(authService);
  }

  /** Control: with the docs switched on they are served, so the 404s above are not a test artefact. */
  @Nested
  @TestPropertySource(properties = {"springdoc.api-docs.enabled=true", "springdoc.swagger-ui.enabled=true"})
  class WhenDocsAreEnabledExplicitly {

    @Test
    void apiDocsAreServed() throws Exception {
      mvc.perform(get("/v3/api-docs")).andExpect(status().isOk());
    }
  }
}
