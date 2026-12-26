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
import jakarta.servlet.DispatcherType;
import jakarta.servlet.RequestDispatcher;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;

class JwtTokenFilterTest {

  private static final long SESSION = 10;
  private final AccessTokens accessTokens =
      new AccessTokens("dGhlIHNlY3JldCBvZiB0aGUgdGVzdHMsIDMyIGJ5dGVzIQ==", "mmm", 900, Clock.systemUTC());
  private final TokenService tokenService = mock(TokenService.class);
  private final SecurityLog securityLog = new SecurityLog(Clock.systemUTC());

  @RegisterExtension final SecurityLogLines lines = new SecurityLogLines();

  @AfterEach
  void clearContext() {
    SecurityContextHolder.clearContext();
  }

  private String tokenOf(long userId) {
    return accessTokens.create(userId, SESSION, Instant.now().plusSeconds(600)).token();
  }

  private MockFilterChain filter(String authorizationHeader) throws Exception {
    return filter(authorizationHeader, DispatcherType.REQUEST);
  }

  private MockFilterChain filter(String authorizationHeader, DispatcherType dispatch) throws Exception {
    var request = new MockHttpServletRequest("GET", "/api/users/me");
    request.setRemoteAddr("203.0.113.7");
    request.setDispatcherType(dispatch);
    if (dispatch == DispatcherType.ERROR) {
      request.setAttribute(RequestDispatcher.ERROR_REQUEST_URI, "/api/users/me"); // Tomcat sets it
    }
    if (authorizationHeader != null) {
      request.addHeader("Authorization", authorizationHeader);
    }
    var chain = new MockFilterChain();
    new JwtTokenFilter(accessTokens, tokenService, securityLog)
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

  /** Lines without the time. */
  private List<String> logged() {
    securityLog.writeCounts();
    return lines.withoutTime();
  }

  @Test
  void aRejectedTokenIsCountedWithTheReason() throws Exception {
    when(tokenService.findSignedIn(any())).thenReturn(Optional.empty());

    filter("Bearer " + tokenOf(99));
    filter("Bearer " + accessTokens.create(7, SESSION, Instant.now().minusSeconds(5)).token());
    filter("Bearer invalid");
    filter("Bearer invalid as well");

    assertThat(logged()).containsExactlyInAnyOrder(
        "event=ACCESS_TOKEN_REJECTED outcome=FAILURE reason=SESSION_OVER user=99 session=10 client=203.0.113.7 count=1",
        "event=ACCESS_TOKEN_REJECTED outcome=FAILURE reason=EXPIRED user=- session=- client=203.0.113.7 count=1",
        "event=ACCESS_TOKEN_REJECTED outcome=FAILURE reason=INVALID user=- session=- client=203.0.113.7 count=2");
  }

  @Test
  void anAcceptedTokenOrNoneIsNoEvent() throws Exception {
    when(tokenService.findSignedIn(any())).thenReturn(Optional.of(new CurrentUser(7L, UserRole.USER, SESSION)));

    filter("Bearer " + tokenOf(7));
    filter(null);
    filter("Basic " + tokenOf(7));

    assertThat(logged()).isEmpty();
  }

  /** Tomcat sends a refused request through the filters again, to the error page. */
  @Test
  void theErrorDispatchCountsNothing() throws Exception {
    filter("Bearer invalid", DispatcherType.ERROR);

    assertThat(logged()).isEmpty();
  }
}
