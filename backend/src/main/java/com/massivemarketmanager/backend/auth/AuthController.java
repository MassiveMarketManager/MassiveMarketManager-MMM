package com.massivemarketmanager.backend.auth;


import com.massivemarketmanager.backend.limits.ClientAddress;
import com.massivemarketmanager.backend.limits.KnownDevices;
import com.massivemarketmanager.backend.limits.Limit;
import com.massivemarketmanager.backend.limits.Limited;
import com.massivemarketmanager.backend.limits.Limiter;
import com.massivemarketmanager.backend.limits.RequestLimitFilter;
import com.massivemarketmanager.backend.limits.SignInRefusedException;
import com.massivemarketmanager.backend.security.SecurityLog;
import com.massivemarketmanager.backend.security.SecurityLog.Event;
import com.massivemarketmanager.backend.security.SecurityLog.Reason;
import com.massivemarketmanager.backend.user.CurrentUserService;
import com.massivemarketmanager.backend.user.User;
import com.massivemarketmanager.backend.user.UserResponseDto;
import jakarta.security.auth.message.AuthException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import java.time.Duration;
import java.util.Arrays;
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
  /** Written here because the services have committed by then and only the request knows the client. */
  private final SecurityLog securityLog;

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
  public CompletableFuture<ResponseEntity<Void>> signUp(@Valid @RequestBody SignUpRequestDto request,
      HttpServletRequest http) {
    long start = System.nanoTime();
    // Before anything depends on the address: every accepted sign-up counts, also for addresses
    // that get no mail. Otherwise the limit would tell which addresses have an account.
    Duration closedFor = limiter.tryTakeSignUp();
    if (!closedFor.isZero()) {
      securityLog.count(Event.REGISTRATION, Reason.SIGN_UP_CLOSED, http);
      return CompletableFuture.failedFuture(new SignUpClosedException(closedFor));
    }
    // One line whatever the address is, and before the remaining time is computed, which then hides it too.
    try {
      Long userId = authService.register(request).orElse(null);
      securityLog.success(Event.REGISTRATION, userId, null, http);
    } catch (RuntimeException e) {
      signUpFailed.occurred(e.getClass().getSimpleName());
      securityLog.failure(Event.REGISTRATION, Reason.ERROR, null, null, http);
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
  public ResponseEntity<Void> verify(@Valid @RequestBody VerifyRequest request, HttpServletRequest http)
      throws AuthException {
    User user;
    try {
      user = verificationService.verify(request.token(), request.email(), request.password());
    } catch (AuthException | PasswordHashingBusyException e) {
      Reason reason = reasonOf(e);
      Long userId = userOf(e);
      if (reason == Reason.INVALID_LINK && userId == null) { // no such link: anybody can send these
        securityLog.count(Event.EMAIL_VERIFICATION, reason, http);
      } else {
        securityLog.failure(Event.EMAIL_VERIFICATION, reason, userId, null, http);
      }
      throw e;
    }
    securityLog.success(Event.EMAIL_VERIFICATION, user.getId(), null, http);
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
    AuthService.SignIn result;
    try {
      result = authService.signIn(request, ClientAddress.of(http), device);
    } catch (AuthException | AccountChangedException e) {
      Reason reason = reasonOf(e);
      if (reason == Reason.INVALID_CREDENTIALS) { // the same call with and without an account: the user can be null
        securityLog.count(Event.SIGN_IN, reason, userOf(e), null, http);
      } else {
        securityLog.failure(Event.SIGN_IN, reason, userOf(e), null, http);
      }
      throw e;
    } catch (PasswordHashingBusyException e) {
      securityLog.count(Event.SIGN_IN, Reason.BUSY, http);
      throw e;
    } catch (SignInRefusedException e) { // not every TooManyAttemptsException: an ordinary limit is no event
      securityLog.count(Event.SIGN_IN, e.reason(), http);
      throw e;
    }
    securityLog.success(Event.SIGN_IN, result.userId(), result.sessionId(), http);
    return ResponseEntity.ok()
        .header(HttpHeaders.CACHE_CONTROL, "no-store")
        .header(HttpHeaders.SET_COOKIE, result.device().toString())
        .header(HttpHeaders.SET_COOKIE, headers(result.session()))
        .body(result.tokens());
  }

  /**
   * The two endpoints below are authenticated by the refresh cookie alone; an access token means
   * nothing here. They need the CSRF header (SecurityConfig). A refusal leaves the cookies as they are:
   * after a 409 they can already be the new ones, from the answer to the request that exchanged the token.
   * If that answer was lost, the browser still has the old token. Refreshing with it after
   * {@link TokenServiceImpl#REPEAT_WINDOW} ends all sessions of the user, if its session is still live.
   *
   * @param cookie null if the cookie is missing, sent twice or not genuine, or if the path is spelled in
   *               another way: refused without asking the database
   */
  @PostMapping("/session/refresh")
  @Limited(Limit.REFRESH)
  public ResponseEntity<AuthResponseDto> refresh(@Valid @RequestBody SessionRefreshRequest request,
      @RequestAttribute(name = RequestLimitFilter.REFRESH_TOKEN, required = false) RefreshTokenSigner.Genuine cookie,
      @CookieValue(SessionCookies.CSRF) String csrfToken, HttpServletRequest http) throws AuthException {
    if (cookie == null) {
      securityLog.count(Event.TOKEN_REFRESH, Reason.INVALID_REFRESH_TOKEN, http);
      throw new AuthException("INVALID_REFRESH_TOKEN");
    }
    AuthService.Refresh result;
    try {
      result = authService.refresh(cookie.token(), request.inactiveSeconds(), csrfToken);
    } catch (AuthException e) {
      securityLog.count(Event.TOKEN_REFRESH, reasonOf(e), cookie.userId(), cookie.sessionId(), http);
      throw e;
    }
    securityLog.success(Event.TOKEN_REFRESH, cookie.userId(), cookie.sessionId(), http);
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
    refreshTokenSigner.readAll(http).forEach(cookie -> authService.logout(cookie.token())
        .ifPresent(userId -> securityLog.success(Event.SIGN_OUT, userId, cookie.sessionId(), http)));
    return ResponseEntity.noContent()
        .header(HttpHeaders.CACHE_CONTROL, "no-store")
        .header(HttpHeaders.SET_COOKIE, headers(SessionCookies.cleared()))
        .build();
  }

  /** The code of an AuthException is only compared, never logged: the log gets nothing but the enum. */
  private static Reason reasonOf(Exception e) {
    return switch (e) {
      case AccountChangedException _ -> Reason.ACCOUNT_CHANGED;
      case PasswordHashingBusyException _ -> Reason.BUSY;
      default -> Arrays.stream(Reason.values()).filter(reason -> reason.name().equals(e.getMessage())).findFirst()
          .orElse(Reason.OTHER);
    };
  }

  private static Long userOf(Exception e) {
    return switch (e) {
      case AccountAuthException known -> known.userId();
      case AccountChangedException changed -> changed.userId();
      default -> null;
    };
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
