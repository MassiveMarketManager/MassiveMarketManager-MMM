package com.massivemarketmanager.backend.limits;

import com.massivemarketmanager.backend.auth.AccessTokens;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Duration;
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
 * <p>A sign-in with a genuine {@link KnownDevices} cookie counts for the account it was issued for
 * instead, as long as that has something left. So nobody behind the same address can use up the
 * sign-ins of a device the owner has used before. The e-mail address is not known yet here: if it turns
 * out to be another account's, {@link SignInGuard} counts the request for the client after all.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
@RequiredArgsConstructor
public class RequestLimitFilter extends OncePerRequestFilter {

  /** Same body as TooManyAttemptsException, written by hand: Spring MVC is not involved yet. */
  public static final String BODY = "{\"error\":\"TOO_MANY_ATTEMPTS\"}";

  /** The {@link KnownDevices.Device} whose own limit has already paid for this request. */
  public static final String DEVICE = "com.massivemarketmanager.backend.limits.device";

  /** Set if the limit of an account has paid for this request, not the one of the client. */
  static final String ACCOUNT = "com.massivemarketmanager.backend.limits.account";

  private static final String AUTH_PATHS = "/api/auth/";
  private static final String CURRENT_USER_PATH = AUTH_PATHS + "me";
  private static final String SIGN_IN_PATH = AUTH_PATHS + "sign-in";

  private final Limiter limiter;
  private final KnownDevices knownDevices;
  private final AccessTokens accessTokens;

  @Override
  protected void doFilterInternal(@NonNull HttpServletRequest request, @NonNull HttpServletResponse response,
      @NonNull FilterChain chain) throws ServletException, IOException {
    // Exactly this spelling: any other one of the same path is simply not exempt.
    var device = SIGN_IN_PATH.equals(request.getRequestURI()) ? knownDevices.read(request) : null;
    if (device != null && limiter.tryTakeKnownDevice(device.accountId()).isZero()) {
      request.setAttribute(DEVICE, device);
      chain.doFilter(request, response);
      return;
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
