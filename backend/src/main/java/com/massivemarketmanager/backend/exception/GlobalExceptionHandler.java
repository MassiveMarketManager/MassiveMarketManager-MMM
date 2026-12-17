package com.massivemarketmanager.backend.exception;

import jakarta.security.auth.message.AuthException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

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
}
