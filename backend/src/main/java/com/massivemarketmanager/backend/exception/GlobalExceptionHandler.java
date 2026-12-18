package com.massivemarketmanager.backend.exception;

import jakarta.security.auth.message.AuthException;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.HandlerMethodValidationException;

import java.io.IOException;
import java.util.Map;

@RestControllerAdvice
public class GlobalExceptionHandler {

  @ExceptionHandler(AuthException.class)
  public ResponseEntity<Map<String, String>> handleAuth(AuthException ex) {
    // Wrong e-mail or password is "not authenticated"; the other codes are client errors.
    HttpStatus status = "INVALID_CREDENTIALS".equals(ex.getMessage())
        ? HttpStatus.UNAUTHORIZED
        : HttpStatus.BAD_REQUEST;
    return ResponseEntity
        .status(status)
        .body(Map.of("error", ex.getMessage()));
  }

  /**
   * Invalid or unreadable request bodies: 400 with the usual minimal error body, and nothing
   * logged. Spring's default handling logs the rejected value of each invalid field at WARN, which
   * for a sign-in or verification request is the user's password (and for every request an
   * attacker-chosen string).
   */
  @ExceptionHandler({MethodArgumentNotValidException.class, HttpMessageNotReadableException.class,
      HandlerMethodValidationException.class})
  public void handleInvalidRequest(HttpServletResponse response) throws IOException {
    response.sendError(HttpStatus.BAD_REQUEST.value());
  }
}
