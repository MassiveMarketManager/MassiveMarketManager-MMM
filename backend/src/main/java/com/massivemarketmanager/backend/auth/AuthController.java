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
   * database writes more than an existing one (measured: about 76 ms vs 71 ms with 2-3 ms jitter),
   * enough to tell them apart statistically; answering never earlier than this hides the difference.
   */
  @Value("${app.auth.sign-up-min-duration}")
  private Duration signUpMinDuration;

  /**
   * Always 202 with an empty body, whether the address is new, pending, active, blocked or deleted:
   * the response must not reveal which addresses have an account (see AuthService.register).
   *
   * <p>The remaining time up to the minimum is waited asynchronously: the request thread and the
   * database connection are released at once (open-in-view is off), only a timer completes the
   * response later. Waiting with Thread.sleep would let a burst of sign-ups occupy every request
   * thread and stop the whole API.
   */
  @PostMapping("/sign-up")
  public CompletableFuture<ResponseEntity<Void>> signUp(@Valid @RequestBody SignUpRequestDto request) {
    long start = System.nanoTime();
    authService.register(request);
    long remaining = signUpMinDuration.toNanos() - (System.nanoTime() - start);
    if (remaining <= 0) {
      // The work took longer than the minimum, so its duration may differ between cases again.
      log.warn("Sign-up took {} ms, more than the minimum response time of {} ms",
          Duration.ofNanos(System.nanoTime() - start).toMillis(), signUpMinDuration.toMillis());
      return CompletableFuture.completedFuture(ResponseEntity.accepted().build());
    }
    return CompletableFuture.supplyAsync(() -> ResponseEntity.accepted().<Void>build(),
        CompletableFuture.delayedExecutor(remaining, TimeUnit.NANOSECONDS));
  }

  /** Needs the token from the e-mail and the password chosen at sign-up, see VerificationService. */
  @PostMapping("/verify")
  public ResponseEntity<Void> verify(@Valid @RequestBody VerifyRequest request) throws AuthException {
    verificationService.verify(request.token(), request.password());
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
