package com.massivemarketmanager.backend.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import com.massivemarketmanager.backend.auth.AccessTokens;
import com.massivemarketmanager.backend.auth.RefreshTokenSigner;
import com.massivemarketmanager.backend.auth.TokenService;
import com.massivemarketmanager.backend.limits.KnownDevices;
import com.massivemarketmanager.backend.limits.Limiter;
import com.massivemarketmanager.backend.user.CurrentUserService;
import com.massivemarketmanager.backend.user.UserController;
import com.massivemarketmanager.backend.user.UserMapperImpl;
import com.massivemarketmanager.backend.user.UserRepository;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.security.autoconfigure.SecurityAutoConfiguration;
import org.springframework.boot.security.autoconfigure.web.servlet.SecurityFilterAutoConfiguration;
import org.springframework.boot.security.autoconfigure.web.servlet.ServletWebSecurityAutoConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(controllers = UserController.class)
@Import({SecurityConfig.class, SpaWebConfig.class, KnownDevices.class, AccessTokens.class, RefreshTokenSigner.class,
    TimeConfig.class, Limiter.class, CurrentUserService.class, UserMapperImpl.class})
@TestPropertySource(properties = "security.jwt.secret=dGhlIHNlY3JldCBvZiB0aGUgdGVzdHMsIDMyIGJ5dGVzIQ==")
@ImportAutoConfiguration({SecurityAutoConfiguration.class, ServletWebSecurityAutoConfiguration.class,
    SecurityFilterAutoConfiguration.class})
class ContentSecurityPolicyWebTest {

  @Autowired MockMvc mvc;
  @MockitoBean TokenService tokenService;
  @MockitoBean UserRepository users;

  /** Written out here: loosening the policy must be a decision and not a side effect. */
  @ParameterizedTest
  @CsvSource({"/page-for-tests.html, 200", "/api/users/me, 401"})
  void pagesAndApiAnswersCarryThePolicy(String path, int status) throws Exception {
    var response = mvc.perform(get(path)).andReturn().getResponse();

    assertThat(response.getStatus()).isEqualTo(status);
    assertThat(response.getHeaders("Content-Security-Policy")).singleElement().asString().satisfies(policy ->
        assertThat(policy.split("; ")).containsExactlyInAnyOrder(
            "default-src 'none'",
            "script-src 'self'",
            "style-src 'self' 'unsafe-inline'",
            "img-src 'self' data:",
            "font-src 'self'",
            "connect-src 'self'",
            "form-action 'self'",
            "base-uri 'none'",
            "frame-ancestors 'none'"));
    assertThat(response.getHeader("Content-Security-Policy-Report-Only")).isNull();
  }
}
