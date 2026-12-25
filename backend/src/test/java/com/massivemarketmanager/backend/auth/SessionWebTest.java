package com.massivemarketmanager.backend.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.massivemarketmanager.backend.config.SecurityConfig;
import com.massivemarketmanager.backend.config.TimeConfig;
import com.massivemarketmanager.backend.limits.KnownDevices;
import com.massivemarketmanager.backend.limits.Limiter;
import com.massivemarketmanager.backend.user.AccountStatus;
import com.massivemarketmanager.backend.user.CurrentUser;
import com.massivemarketmanager.backend.user.CurrentUserService;
import com.massivemarketmanager.backend.user.User;
import com.massivemarketmanager.backend.user.UserController;
import com.massivemarketmanager.backend.user.UserMapperImpl;
import com.massivemarketmanager.backend.user.UserRepository;
import com.massivemarketmanager.backend.user.UserRole;
import jakarta.security.auth.message.AuthException;
import java.time.Instant;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.security.autoconfigure.SecurityAutoConfiguration;
import org.springframework.boot.security.autoconfigure.web.servlet.SecurityFilterAutoConfiguration;
import org.springframework.boot.security.autoconfigure.web.servlet.ServletWebSecurityAutoConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

/** Sessions (#103) as a client sees them: the answers to a refresh, and who the current user is. */
@WebMvcTest(controllers = {AuthController.class, UserController.class})
@Import({SecurityConfig.class, KnownDevices.class, AccessTokens.class, TimeConfig.class, Limiter.class,
    CurrentUserService.class, UserMapperImpl.class})
@TestPropertySource(properties = "security.jwt.secret=dGhlIHNlY3JldCBvZiB0aGUgdGVzdHMsIDMyIGJ5dGVzIQ==")
@ImportAutoConfiguration({SecurityAutoConfiguration.class, ServletWebSecurityAutoConfiguration.class,
    SecurityFilterAutoConfiguration.class})
class SessionWebTest {

  @Autowired MockMvc mvc;
  @Autowired AccessTokens accessTokens;
  @MockitoBean AuthService authService;
  @MockitoBean VerificationService verificationService;
  @MockitoBean TokenService tokenService;
  @MockitoBean UserRepository users;

  private MockHttpServletResponse send(String path) throws Exception {
    return mvc.perform(post(path).contentType(MediaType.APPLICATION_JSON).content("{\"refreshToken\":\"r\"}"))
        .andReturn().getResponse();
  }

  /** 401 means "sign in", 409 "your other request has the new tokens": a page must not mix them up. */
  @ParameterizedTest
  @CsvSource({"INVALID_REFRESH_TOKEN, 401", "REFRESH_TOKEN_ALREADY_EXCHANGED, 409", "INVALID_INACTIVITY, 400"})
  void aRefusedRefreshSaysWhatToDo(String code, int status) throws Exception {
    when(authService.refresh(any(), anyLong())).thenThrow(new AuthException(code));

    var response = send("/api/auth/refresh");

    assertThat(response.getStatus()).isEqualTo(status);
    assertThat(response.getContentAsString()).isEqualTo("{\"error\":\"" + code + "\"}");
  }

  @Test
  void theTokenOfTheRequestIsExchangedAndUsedToSignOut() throws Exception {
    when(authService.refresh(any(), anyLong())).thenReturn(new AuthResponseDto("a", "r2", "Bearer", 900, null));

    assertThat(send("/api/auth/refresh").getStatus()).isEqualTo(200);
    assertThat(send("/api/auth/logout").getStatus()).isEqualTo(204);

    verify(authService).refresh("r", 0);
    verify(authService).logout("r");
  }

  private MockHttpServletResponse read(String path) throws Exception {
    String token = accessTokens.create(7, 70, Instant.now().plusSeconds(600)).token();
    return mvc.perform(get(path).header("Authorization", "Bearer " + token)).andReturn().getResponse();
  }

  @ParameterizedTest
  @ValueSource(strings = {"/api/users/me", "/api/auth/me"})
  void theCurrentUserIsTheOneOfTheSession(String path) throws Exception {
    when(tokenService.findSignedIn(new AccessTokens.Subject(7, 70)))
        .thenReturn(Optional.of(new CurrentUser(7L, UserRole.USER, 70L)));
    when(users.findById(7L)).thenReturn(Optional.of(User.builder().id(7L).email("alice@example.com")
        .passwordHash("hash").accountStatus(AccountStatus.ACTIVE).build()));

    var response = read(path);

    assertThat(response.getStatus()).isEqualTo(200);
    assertThat(response.getContentAsString())
        .isEqualTo("{\"id\":7,\"email\":\"alice@example.com\",\"role\":\"USER\",\"status\":null}");
  }

  @ParameterizedTest
  @ValueSource(strings = {"/api/users/me", "/api/auth/me"})
  void aGenuineTokenOfAnEndedSessionIsRefused(String path) throws Exception {
    when(tokenService.findSignedIn(any())).thenReturn(Optional.empty());

    assertThat(read(path).getStatus()).isEqualTo(401);
  }
}
