package com.massivemarketmanager.backend.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.massivemarketmanager.backend.auth.TokenService;
import com.massivemarketmanager.backend.user.AccountStatus;
import com.massivemarketmanager.backend.user.User;
import com.massivemarketmanager.backend.user.UserRepository;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;

class JwtTokenFilterTest {

  @AfterEach
  void clearContext() {
    SecurityContextHolder.clearContext();
  }

  @ParameterizedTest
  @EnumSource(AccountStatus.class)
  void authenticatesOnlyActiveAccounts(AccountStatus status) throws Exception {
    var tokenService = mock(TokenService.class);
    var userRepository = mock(UserRepository.class);
    when(tokenService.validateAccessToken("valid")).thenReturn(true);
    when(tokenService.getUserIdFromAccess("valid")).thenReturn(7L);
    var user = User.builder().id(7L).email("alice@example.com").passwordHash("hash").build();
    user.setAccountStatus(status);
    when(userRepository.findById(7L)).thenReturn(Optional.of(user));

    var request = new MockHttpServletRequest("GET", "/api/users/me");
    request.addHeader("Authorization", "Bearer valid");
    var chain = new MockFilterChain();

    new JwtTokenFilter(tokenService, userRepository)
        .doFilter(request, new MockHttpServletResponse(), chain);

    assertThat(chain.getRequest()).as("the request always continues down the chain").isNotNull();
    if (status == AccountStatus.ACTIVE) {
      assertThat(SecurityContextHolder.getContext().getAuthentication()).isNotNull();
    } else {
      assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
    }
  }
}
