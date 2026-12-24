package com.massivemarketmanager.backend.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.massivemarketmanager.backend.auth.AccessTokens;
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

  private final AccessTokens accessTokens =
      new AccessTokens("dGhlIHNlY3JldCBvZiB0aGUgdGVzdHMsIDMyIGJ5dGVzIQ==", "mmm", 900);
  private final UserRepository userRepository = mock(UserRepository.class);

  @AfterEach
  void clearContext() {
    SecurityContextHolder.clearContext();
  }

  private String tokenOf(long userId) {
    return accessTokens.create(User.builder().id(userId).build()).token();
  }

  private MockFilterChain filter(String authorizationHeader) throws Exception {
    var request = new MockHttpServletRequest("GET", "/api/users/me");
    if (authorizationHeader != null) {
      request.addHeader("Authorization", authorizationHeader);
    }
    var chain = new MockFilterChain();
    new JwtTokenFilter(accessTokens, userRepository)
        .doFilter(request, new MockHttpServletResponse(), chain);
    assertThat(chain.getRequest()).as("the request always continues down the chain").isNotNull();
    return chain;
  }

  @ParameterizedTest
  @EnumSource(AccountStatus.class)
  void authenticatesOnlyActiveAccounts(AccountStatus status) throws Exception {
    var user = User.builder().id(7L).email("alice@example.com").passwordHash("hash").build();
    user.setAccountStatus(status);
    when(userRepository.findById(7L)).thenReturn(Optional.of(user));

    filter("Bearer " + tokenOf(7));

    if (status == AccountStatus.ACTIVE) {
      assertThat(SecurityContextHolder.getContext().getAuthentication()).isNotNull();
    } else {
      assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
    }
  }

  @Test
  void invalidTokenLeavesTheRequestAnonymous() throws Exception {
    filter("Bearer invalid");

    assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
    verify(userRepository, never()).findById(any());
  }

  @Test
  void unknownUserLeavesTheRequestAnonymous() throws Exception {
    when(userRepository.findById(99L)).thenReturn(Optional.empty());

    filter("Bearer " + tokenOf(99));

    assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
    verify(userRepository).findById(99L);
  }

  @Test
  void requestWithoutBearerTokenIsNotInspected() throws Exception {
    filter(null);
    filter("x"); // shorter than the prefix
    filter("Basic " + tokenOf(7));
    filter("Digest " + tokenOf(7)); // as long as "Bearer ": only the name of the scheme is wrong

    assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
    verify(userRepository, never()).findById(any());
  }
}
