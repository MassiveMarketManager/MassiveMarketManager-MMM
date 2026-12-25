package com.massivemarketmanager.backend.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.massivemarketmanager.backend.auth.AccessTokens;
import com.massivemarketmanager.backend.auth.TokenService;
import com.massivemarketmanager.backend.user.CurrentUser;
import com.massivemarketmanager.backend.user.UserRole;
import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;

class JwtTokenFilterTest {

  private static final long SESSION = 10;
  private final AccessTokens accessTokens =
      new AccessTokens("dGhlIHNlY3JldCBvZiB0aGUgdGVzdHMsIDMyIGJ5dGVzIQ==", "mmm", 900, Clock.systemUTC());
  private final TokenService tokenService = mock(TokenService.class);

  @AfterEach
  void clearContext() {
    SecurityContextHolder.clearContext();
  }

  private String tokenOf(long userId) {
    return accessTokens.create(userId, SESSION, Instant.now().plusSeconds(600)).token();
  }

  private MockFilterChain filter(String authorizationHeader) throws Exception {
    var request = new MockHttpServletRequest("GET", "/api/users/me");
    if (authorizationHeader != null) {
      request.addHeader("Authorization", authorizationHeader);
    }
    var chain = new MockFilterChain();
    new JwtTokenFilter(accessTokens, tokenService)
        .doFilter(request, new MockHttpServletResponse(), chain);
    assertThat(chain.getRequest()).as("the request always continues down the chain").isNotNull();
    return chain;
  }

  @Test
  void authenticatesTheUserOfALiveSession() throws Exception {
    var user = new CurrentUser(7L, UserRole.ADMIN, SESSION);
    when(tokenService.findSignedIn(new AccessTokens.Subject(7, SESSION))).thenReturn(Optional.of(user));

    filter("Bearer " + tokenOf(7));

    var authentication = SecurityContextHolder.getContext().getAuthentication();
    assertThat(authentication.getPrincipal()).isEqualTo(user);
    assertThat(authentication.getAuthorities()).extracting(a -> a.getAuthority()).containsExactly("ROLE_ADMIN");
  }

  @Test
  void invalidTokenLeavesTheRequestAnonymous() throws Exception {
    filter("Bearer invalid");

    assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
    verify(tokenService, never()).findSignedIn(any());
  }

  /** Which sessions and accounts that are, SessionsPostgresTest checks against the real query. */
  @Test
  void anEndedSessionOrAnAccountThatIsNotActiveLeavesTheRequestAnonymous() throws Exception {
    when(tokenService.findSignedIn(any())).thenReturn(Optional.empty());

    filter("Bearer " + tokenOf(99));

    assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
    verify(tokenService).findSignedIn(new AccessTokens.Subject(99, SESSION));
  }

  @Test
  void requestWithoutBearerTokenIsNotInspected() throws Exception {
    filter(null);
    filter("x"); // shorter than the prefix
    filter("Basic " + tokenOf(7));
    filter("Digest " + tokenOf(7)); // as long as "Bearer ": only the name of the scheme is wrong

    assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
    verify(tokenService, never()).findSignedIn(any());
  }
}
