package com.massivemarketmanager.backend.auth;


import com.massivemarketmanager.backend.user.CurrentUserService;
import com.massivemarketmanager.backend.user.UserResponseDto;
import jakarta.security.auth.message.AuthException;
import jakarta.validation.Valid;
import java.time.Duration;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("api/auth")
@RequiredArgsConstructor
public class AuthController {

  private final AuthService authService;
  private final VerificationService verificationService;
  private final CurrentUserService currentUserService;

  /**
   * Shortest time a sign-up takes to answer. A new address costs a few database writes more than an
   * existing one (measured: about 76 ms vs 71 ms with 2-3 ms jitter), enough to tell them apart
   * statistically; answering never earlier than this hides the difference.
   */
  @Value("${app.auth.sign-up-min-duration:250ms}")
  private Duration signUpMinDuration;

  /**
   * Always 202 with an empty body, whether the address is new, pending, active, blocked or deleted:
   * the response must not reveal which addresses have an account (see AuthService.register).
   */
  @PostMapping("/sign-up")
  public ResponseEntity<Void> signUp(@Valid @RequestBody SignUpRequestDto request) {
    long deadline = System.nanoTime() + signUpMinDuration.toNanos();
    try {
      authService.register(request);
    } catch (DataIntegrityViolationException _) {
      // A concurrent sign-up for the same address won the race: the address exists now, which is
      // the "existing address" case. Rolled back, so no mail is sent for this attempt.
    } finally {
      waitUntil(deadline);
    }
    return ResponseEntity.accepted().build();
  }

  private static void waitUntil(long deadlineNanos) {
    long remaining = deadlineNanos - System.nanoTime();
    if (remaining <= 0) {
      return;
    }
    try {
      Thread.sleep(Duration.ofNanos(remaining));
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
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
