package com.massivemarketmanager.backend.auth;


import com.massivemarketmanager.backend.user.CurrentUserService;
import com.massivemarketmanager.backend.user.UserResponseDto;
import jakarta.security.auth.message.AuthException;
import jakarta.validation.Valid;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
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
   */
  @PostMapping("/sign-up")
  public CompletableFuture<ResponseEntity<Void>> signUp(@Valid @RequestBody SignUpRequestDto request) {
    long start = System.nanoTime();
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
  public ResponseEntity<Void> verify(@Valid @RequestBody VerifyRequest request) throws AuthException {
    verificationService.verify(request.token(), request.email(), request.password());
    return ResponseEntity.noContent().build();
  }

  /** 204 when the link can be used, otherwise the reason (expired, already confirmed, invalid). */
  @PostMapping("/verify/check")
  public ResponseEntity<Void> checkVerificationLink(@Valid @RequestBody VerifyCheckRequest request)
      throws AuthException {
    verificationService.check(request.token());
    return ResponseEntity.noContent().build();
  }

  @PostMapping("/resend-verification")
  public ResponseEntity<Void> resend(@Valid @RequestBody ResendVerificationRequest request) {
    authService.resendVerification(request.email());
    return ResponseEntity.noContent().build();
  }

  @PostMapping("/sign-in")
  public ResponseEntity<AuthResponseDto> signIn(@Valid @RequestBody SignInRequestDto request) throws AuthException {
    AuthResponseDto body = authService.signIn(request);
    return ResponseEntity.ok()
        .header(HttpHeaders.CACHE_CONTROL, "no-store")
        .body(body);
  }

  @PostMapping("/refresh")
  public ResponseEntity<AuthResponseDto> refresh(@Valid @RequestBody RefreshRequestDto request) throws AuthException {
    AuthResponseDto body = authService.refresh(request.refreshToken());
    return ResponseEntity.ok()
        .header(HttpHeaders.CACHE_CONTROL, "no-store")
        .body(body);
  }

  @PostMapping("/logout")
  public ResponseEntity<Void> logout(@Valid @RequestBody RefreshRequestDto request) {
    authService.logout(request.refreshToken());
    return ResponseEntity.noContent().build();
  }

  @GetMapping("/me")
  public ResponseEntity<UserResponseDto> getCurrentUser() {
    UserResponseDto userDto = currentUserService.getCurrentUserDto();
    return ResponseEntity.ok(userDto);
  }
}
