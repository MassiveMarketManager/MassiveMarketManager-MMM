package com.massivemarketmanager.backend.limits;

import com.massivemarketmanager.backend.auth.AccessTokens;
import com.massivemarketmanager.backend.auth.RefreshTokenSigner;
import com.massivemarketmanager.backend.auth.SessionCookies;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Duration;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.jspecify.annotations.NonNull;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * The overall limit per client, for every path and before anything else happens: no body is read and no
 * database is asked. A refused request costs next to nothing.
 *
 * <p>A request with a valid access token counts for its account instead: nobody behind the same address
 * can stop a signed-in user, and more addresses or tokens do not give an account more requests. An
 * invalid, expired or forged token counts for the client. The check comes before the limit, so its cost
 * is bounded: it decodes and parses at most 1024 characters and computes at most one HMAC.
 *
 * <p>A sign-in with a genuine {@link KnownDevices} cookie counts for the cookie and the account it was
 * issued for instead, as long as both have something left. So nobody behind the same address can use up the
 * sign-ins of a device the owner has used before, and one cookie alone cannot use up those of the owner's
 * other devices. The e-mail address is not known yet here: if it turns out to be another account's,
 * {@link SignInGuard} counts the request for the client after all. After too many wrong passwords a cookie is
 * treated like none.
 *
 * <p>Refreshing or signing out with a genuine refresh cookie counts for the session and its account
 * instead, as long as both have something left. So nobody behind the same address can end the work of
 * somebody who is signed in. Genuine includes tokens that are no longer valid, which only the database
 * knows. If somebody uses up the limits with an old one, the client pays: the owner is stopped only when
 * the owner's address has nothing left either.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
@RequiredArgsConstructor
public class RequestLimitFilter extends OncePerRequestFilter {

  /** Same body as TooManyAttemptsException, written by hand: Spring MVC is not involved yet. */
  public static final String BODY = "{\"error\":\"TOO_MANY_ATTEMPTS\"}";

  /** The {@link KnownDevices.Device} if its limit and the one of its account have already paid for this request. */
  public static final String DEVICE = "com.massivemarketmanager.backend.limits.device";

  /** Set if the limit of an account has paid for this request, not the one of the client. */
  static final String ACCOUNT = "com.massivemarketmanager.backend.limits.account";

  /**
   * The {@link RefreshTokenSigner.Genuine} refresh token of the request, whoever pays; only at the paths
   * below, and only if there is exactly one cookie. Refreshing reads it from here, not from the cookie.
   * Signing out reads all cookies itself (AuthController).
   */
  public static final String REFRESH_TOKEN = "com.massivemarketmanager.backend.limits.refreshToken";

  /** Set if the limits of a session and its account have paid for this request. */
  static final String SESSION = "com.massivemarketmanager.backend.limits.session";

  private static final String AUTH_PATHS = "/api/auth/";
  private static final String CURRENT_USER_PATH = AUTH_PATHS + "me";
  private static final String SIGN_IN_PATH = AUTH_PATHS + "sign-in";
  private static final Set<String> SESSION_PATHS =
      Set.of(SessionCookies.PATH + "/refresh", SessionCookies.PATH + "/logout");

  private final Limiter limiter;
  private final KnownDevices knownDevices;
  private final AccessTokens accessTokens;
  private final RefreshTokenSigner refreshTokens;

  @Override
  protected void doFilterInternal(@NonNull HttpServletRequest request, @NonNull HttpServletResponse response,
      @NonNull FilterChain chain) throws ServletException, IOException {
    // Exactly this spelling: any other one of the same path is simply not exempt.
    var device = SIGN_IN_PATH.equals(request.getRequestURI()) ? knownDevices.read(request) : null;
    if (device != null && !limiter.isUsedUp(device) && limiter.tryTakeDeviceSignIn(device).isZero()) {
      request.setAttribute(DEVICE, device);
      chain.doFilter(request, response);
      return;
    }
    var refreshToken = SESSION_PATHS.contains(request.getRequestURI()) ? refreshTokens.read(request).orElse(null) : null;
    if (refreshToken != null) {
      request.setAttribute(REFRESH_TOKEN, refreshToken);
      if (limiter.tryTakeSession(refreshToken.sessionId(), refreshToken.userId()).isZero()) {
        request.setAttribute(SESSION, true);
        chain.doFilter(request, response);
        return;
      }
    }
    Long account = countsForTheClient(request.getRequestURI()) ? null : accessTokens.userIdOf(request).orElse(null);
    Duration wait;
    if (account == null) {
      wait = limiter.tryTake(ClientAddress.of(request), Limit.ALL_REQUESTS);
    } else {
      request.setAttribute(ACCOUNT, account);
      wait = limiter.tryTakeAccount(account); // if nothing is left, the client does not pay instead
    }
    if (wait.isZero()) {
      chain.doFilter(request, response);
      return;
    }
    response.setStatus(HttpStatus.TOO_MANY_REQUESTS.value());
    response.setHeader(HttpHeaders.RETRY_AFTER, String.valueOf(TooManyAttemptsException.seconds(wait)));
    response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
    response.setContentType(MediaType.APPLICATION_JSON_VALUE);
    response.getWriter().write(BODY);
  }

  /**
   * Signing in, up and out, confirming and refreshing: an access token must not lift their limits, and
   * a stolen one that has used up the account's limit must not keep the owner from signing out. Another
   * spelling of these paths counts for the account here and for the client in {@link LimitConfig}.
   */
  private static boolean countsForTheClient(String uri) {
    return uri.startsWith(AUTH_PATHS) && !uri.equals(CURRENT_USER_PATH);
  }
}
