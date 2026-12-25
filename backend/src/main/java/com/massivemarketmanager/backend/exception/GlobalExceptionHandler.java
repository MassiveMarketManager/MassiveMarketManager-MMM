package com.massivemarketmanager.backend.exception;

import com.massivemarketmanager.backend.auth.PasswordHashingBusyException;
import com.massivemarketmanager.backend.auth.SignUpByInvitationException;
import com.massivemarketmanager.backend.auth.SignUpClosedException;
import com.massivemarketmanager.backend.limits.TooManyAttemptsException;
import jakarta.security.auth.message.AuthException;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.BindException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import java.io.IOException;
import java.util.Map;

@RestControllerAdvice
public class GlobalExceptionHandler {

  @ExceptionHandler(AuthException.class)
  public ResponseEntity<Map<String, String>> handleAuth(AuthException ex) {
    HttpStatus status = switch (ex.getMessage()) {
      // "Not authenticated": wrong e-mail or password, or no session that could be continued.
      case "INVALID_CREDENTIALS", "INVALID_REFRESH_TOKEN" -> HttpStatus.UNAUTHORIZED;
      // The session goes on, with the tokens of the earlier answer.
      case "REFRESH_TOKEN_ALREADY_EXCHANGED" -> HttpStatus.CONFLICT;
      default -> HttpStatus.BAD_REQUEST;
    };
    return ResponseEntity
        .status(status)
        .body(Map.of("error", ex.getMessage()));
  }

  /** Never says which limit it was, nor anything about the address. */
  @ExceptionHandler(TooManyAttemptsException.class)
  public ResponseEntity<Map<String, String>> handleTooManyAttempts(TooManyAttemptsException ex) {
    return ResponseEntity
        .status(HttpStatus.TOO_MANY_REQUESTS)
        .header(HttpHeaders.RETRY_AFTER, String.valueOf(ex.retryAfterSeconds()))
        .header(HttpHeaders.CACHE_CONTROL, "no-store")
        .body(Map.of("error", "TOO_MANY_ATTEMPTS"));
  }

  /** The same for every address, so not a 202 that promises a mail nobody sends. */
  @ExceptionHandler(SignUpClosedException.class)
  public ResponseEntity<Map<String, String>> handleSignUpClosed(SignUpClosedException ex) {
    return ResponseEntity
        .status(HttpStatus.SERVICE_UNAVAILABLE)
        .header(HttpHeaders.RETRY_AFTER, String.valueOf(ex.retryAfterSeconds()))
        .header(HttpHeaders.CACHE_CONTROL, "no-store")
        .body(Map.of("error", "SIGN_UP_CLOSED"));
  }

  /** Thrown before the body is read: the same for every address and everything that is not one. */
  @ExceptionHandler(SignUpByInvitationException.class)
  public ResponseEntity<Map<String, String>> handleSignUpByInvitation() {
    return ResponseEntity
        .status(HttpStatus.FORBIDDEN)
        .header(HttpHeaders.CACHE_CONTROL, "no-store")
        .body(Map.of("error", "SIGN_UP_BY_INVITATION"));
  }

  /** Same answer for every address: it depends on the load, or the right password was given (AuthService.signIn). */
  @ExceptionHandler(PasswordHashingBusyException.class)
  public ResponseEntity<Map<String, String>> handleBusy() {
    return ResponseEntity
        .status(HttpStatus.SERVICE_UNAVAILABLE)
        .header(HttpHeaders.RETRY_AFTER, "2")
        .body(Map.of("error", "SERVER_BUSY"));
  }

  /**
   * Client errors whose messages contain values from the request: 400 with the usual minimal error
   * body, and nothing logged. Spring's default resolver logs each resolved exception's message at
   * WARN, and these messages quote the rejected value (for a sign-in or verification request: the
   * user's password; for a malformed body: a piece of it; for a parameter: its value). The other
   * request errors keep Spring's default answers, without that warning ({@link JsonErrorConfig}),
   * and server errors stay visible.
   */
  @ExceptionHandler({BindException.class, HttpMessageNotReadableException.class,
      HandlerMethodValidationException.class, MethodArgumentTypeMismatchException.class})
  public void handleInvalidRequest(HttpServletResponse response) throws IOException {
    // Committed: the client stopped sending, Tomcat has already closed the connection. Answering
    // would throw, and Spring would log a stack trace for every such connection (20 KB each).
    if (!response.isCommitted()) {
      response.sendError(HttpStatus.BAD_REQUEST.value());
    }
  }
}
