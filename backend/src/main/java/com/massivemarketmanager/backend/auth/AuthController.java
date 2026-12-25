package com.massivemarketmanager.backend.auth;


import com.massivemarketmanager.backend.limits.ClientAddress;
import com.massivemarketmanager.backend.limits.KnownDevices;
import com.massivemarketmanager.backend.limits.Limit;
import com.massivemarketmanager.backend.limits.Limited;
import com.massivemarketmanager.backend.limits.Limiter;
import com.massivemarketmanager.backend.limits.RequestLimitFilter;
import com.massivemarketmanager.backend.user.CurrentUserService;
import com.massivemarketmanager.backend.user.UserResponseDto;
import jakarta.security.auth.message.AuthException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@Slf4j
@RestController
@RequestMapping("api/auth")
@RequiredArgsConstructor
public class AuthController {

  private final AuthService authService;
  private final VerificationService verificationService;
  private final CurrentUserService currentUserService;
  private final Limiter limiter;
  private final KnownDevices knownDevices;
  private final RefreshTokenSigner refreshTokenSigner;

  /**
   * Shortest time a sign-up takes to answer (application.properties). A new address costs a few
   * database writes more than an existing one, which is measurable; answering never earlier than
   * this hides the difference. Re-measure whenever the sign-up path changes.
   */
  @Value("${app.auth.sign-up-min-duration}")
  private Duration signUpMinDuration;

  /**
   * Always 202 with an empty body, whether the address is new, pending, active, blocked or deleted,
   * and also when the work fails: the response must not reveal which addresses have an account
   * (see AuthService.register). A failure is logged (throttled, without the address); the user
   * simply gets no mail and can sign up again.
   *
   * <p>The remaining time up to the minimum is waited asynchronously: the request thread and the
   * database connection are released at once (open-in-view is off), only a timer completes the
   * response later. Waiting with Thread.sleep would let a burst of sign-ups occupy every request
   * thread and stop the whole API.
   *
   * <p>While public sign-up is closed (the default) none of this runs: 403 for everyone.
   */
  @PostMapping("/sign-up")
  @RequiresPublicSignUp
  @Limited(Limit.SIGN_UP)
  public CompletableFuture<ResponseEntity<Void>> signUp(@Valid @RequestBody SignUpRequestDto request) {
    long start = System.nanoTime();
    // Before anything depends on the address: every accepted sign-up counts, also for addresses
    // that get no mail. Otherwise the limit would tell which addresses have an account.
    Duration closedFor = limiter.tryTakeSignUp();
    if (!closedFor.isZero()) {
      return CompletableFuture.failedFuture(new SignUpClosedException(closedFor));
    }
    try {
      authService.register(request);
    } catch (RuntimeException e) {
      signUpFailed.occurred(e.getClass().getSimpleName());
    }
    long remaining = signUpMinDuration.toNanos() - (System.nanoTime() - start);
    if (remaining <= 0) {
      // The work took longer than the minimum, so its duration may differ between cases again.
      // Throttled: anyone can cause slow sign-ups, so the log must not grow with them.
      slowSignUp.occurred(Duration.ofNanos(System.nanoTime() - start).toMillis() + " ms, minimum "
          + signUpMinDuration.toMillis() + " ms");
      return CompletableFuture.completedFuture(ResponseEntity.accepted().build());
    }
    return CompletableFuture.supplyAsync(() -> ResponseEntity.accepted().build(),
        CompletableFuture.delayedExecutor(remaining, TimeUnit.NANOSECONDS));
  }

  private final ThrottledWarning slowSignUp =
      new ThrottledWarning(log, "Sign-up took longer than the minimum response time");
  private final ThrottledWarning signUpFailed =
      new ThrottledWarning(log, "Sign-up failed; answered like a successful one");

  /**
   * Confirms the address and sets the password the link holder chooses now; needs the token, the
   * account's e-mail address and the new password. See VerificationService.verify.
   */
  @PostMapping("/verify")
  @Limited(Limit.VERIFY)
  public ResponseEntity<Void> verify(@Valid @RequestBody VerifyRequest request) throws AuthException {
    var user = verificationService.verify(request.token(), request.email(), request.password());
    // The browser that confirmed the address is known from the start: nobody can use up the
    // attempts of its first sign-in either.
    return ResponseEntity.noContent().header(HttpHeaders.SET_COOKIE, knownDevices.cookie(user).toString()).build();
  }

  /** 204 when the link can be used, otherwise the reason (expired, already confirmed, invalid). */
  @PostMapping("/verify/check")
  @Limited(Limit.VERIFY)
  public ResponseEntity<Void> checkVerificationLink(@Valid @RequestBody VerifyCheckRequest request)
      throws AuthException {
    verificationService.check(request.token());
    return ResponseEntity.noContent().build();
  }

  @PostMapping("/sign-in")
  @Limited(Limit.SIGN_IN)
  public ResponseEntity<AuthResponseDto> signIn(@Valid @RequestBody SignInRequestDto request, HttpServletRequest http,
      @RequestAttribute(name = RequestLimitFilter.DEVICE, required = false) KnownDevices.Device device) throws AuthException {
    var result = authService.signIn(request, ClientAddress.of(http), device);
    return ResponseEntity.ok()
        .header(HttpHeaders.CACHE_CONTROL, "no-store")
        .header(HttpHeaders.SET_COOKIE, result.device().toString())
        .header(HttpHeaders.SET_COOKIE, headers(result.session()))
        .body(result.tokens());
  }

  /**
   * The two endpoints below are authenticated by the refresh cookie alone; an access token means
   * nothing here. They need the CSRF header (SecurityConfig). A refusal leaves the cookies as they are:
   * after a 409 the browser already has the new ones, or is about to get them.
   *
   * @param cookie null if the cookie is missing, sent twice or not genuine, or if the path is spelled in
   *               another way: refused without asking the database
   */
  @PostMapping("/session/refresh")
  @Limited(Limit.REFRESH)
  public ResponseEntity<AuthResponseDto> refresh(@Valid @RequestBody SessionRefreshRequest request,
      @RequestAttribute(name = RequestLimitFilter.REFRESH_TOKEN, required = false) RefreshTokenSigner.Genuine cookie,
      @CookieValue(SessionCookies.CSRF) String csrfToken) throws AuthException {
    if (cookie == null) {
      throw new AuthException("INVALID_REFRESH_TOKEN");
    }
    var result = authService.refresh(cookie.token(), request.inactiveSeconds(), csrfToken);
    return ResponseEntity.ok()
        .header(HttpHeaders.CACHE_CONTROL, "no-store")
        .header(HttpHeaders.SET_COOKIE, headers(result.session()))
        .body(result.tokens());
  }

  /**
   * 204 also without a genuine cookie: signing out twice is not an error. But 204 must not hide that the
   * session of a genuine cookie lives on, so unlike refreshing this reads the cookies itself: it works
   * however the path is spelled, and with several cookies for every genuine one.
   */
  @PostMapping("/session/logout")
  @Limited(Limit.REFRESH)
  public ResponseEntity<Void> logout(HttpServletRequest http) {
    refreshTokenSigner.readAll(http).forEach(cookie -> authService.logout(cookie.token()));
    return ResponseEntity.noContent()
        .header(HttpHeaders.CACHE_CONTROL, "no-store")
        .header(HttpHeaders.SET_COOKIE, headers(SessionCookies.cleared()))
        .build();
  }

  private static String[] headers(List<ResponseCookie> cookies) {
    return cookies.stream().map(ResponseCookie::toString).toArray(String[]::new);
  }

  @GetMapping("/me")
  public ResponseEntity<UserResponseDto> getCurrentUser() {
    UserResponseDto userDto = currentUserService.getCurrentUserDto();
    return ResponseEntity.ok(userDto);
  }
}
