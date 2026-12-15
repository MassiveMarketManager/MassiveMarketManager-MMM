package com.massivemarketmanager.backend.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.massivemarketmanager.backend.auth.TokenService;
import com.massivemarketmanager.backend.user.AccountStatus;
import com.massivemarketmanager.backend.user.User;
import com.massivemarketmanager.backend.user.UserRepository;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;

class JwtTokenFilterTest {

  private final TokenService tokenService = mock(TokenService.class);
  private final UserRepository userRepository = mock(UserRepository.class);

  @AfterEach
  void clearContext() {
    SecurityContextHolder.clearContext();
  }

  private MockFilterChain filter(String authorizationHeader) throws Exception {
    var request = new MockHttpServletRequest("GET", "/api/users/me");
    if (authorizationHeader != null) {
      request.addHeader("Authorization", authorizationHeader);
    }
    var chain = new MockFilterChain();
    new JwtTokenFilter(tokenService, userRepository)
        .doFilter(request, new MockHttpServletResponse(), chain);
    assertThat(chain.getRequest()).as("the request always continues down the chain").isNotNull();
    return chain;
  }

  @ParameterizedTest
  @EnumSource(AccountStatus.class)
  void authenticatesOnlyActiveAccounts(AccountStatus status) throws Exception {
    when(tokenService.userIdFromAccessToken("valid")).thenReturn(Optional.of(7L));
    var user = User.builder().id(7L).email("alice@example.com").passwordHash("hash").build();
    user.setAccountStatus(status);
    when(userRepository.findById(7L)).thenReturn(Optional.of(user));

    filter("Bearer valid");

    if (status == AccountStatus.ACTIVE) {
      assertThat(SecurityContextHolder.getContext().getAuthentication()).isNotNull();
    } else {
      assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
    }
  }

  @Test
  void invalidTokenLeavesTheRequestAnonymous() throws Exception {
    when(tokenService.userIdFromAccessToken("invalid")).thenReturn(Optional.empty());

    filter("Bearer invalid");

    assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
    verify(userRepository, never()).findById(any());
  }

  @Test
  void unknownUserLeavesTheRequestAnonymous() throws Exception {
    when(tokenService.userIdFromAccessToken("orphan")).thenReturn(Optional.of(99L));
    when(userRepository.findById(99L)).thenReturn(Optional.empty());

    filter("Bearer orphan");

    assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
  }

  @Test
  void requestWithoutBearerTokenIsNotInspected() throws Exception {
    filter(null);
    filter("Basic dXNlcjpwYXNz");

    assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
    verify(tokenService, never()).userIdFromAccessToken(any());
  }
}
