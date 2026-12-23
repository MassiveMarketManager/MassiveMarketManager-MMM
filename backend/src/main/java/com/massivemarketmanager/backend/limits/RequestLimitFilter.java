package com.massivemarketmanager.backend.limits;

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
 * The overall limit per client, for every path and before anything else happens: no body, no JSON, no
 * token check, no database. A refused request costs next to nothing.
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

  private static final String SIGN_IN_PATH = "/api/auth/sign-in";

  private final Limiter limiter;
  private final KnownDevices knownDevices;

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
    Duration wait = limiter.tryTake(ClientAddress.of(request), Limit.ALL_REQUESTS);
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
}
