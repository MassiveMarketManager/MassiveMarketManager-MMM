package com.massivemarketmanager.backend.auth;

import com.massivemarketmanager.backend.user.UserSummaryDto;

public record AuthResponseDto(
        String accessToken,      // JWT
        String refreshToken,     // ротируемый
        String tokenType,        // "Bearer"
        long expiresIn,          // сек
        UserSummaryDto user
) {
  /** Never prints the tokens. */
  @Override
  public String toString() {
    return "AuthResponseDto[accessToken=<redacted>, refreshToken=<redacted>, tokenType=" + tokenType
        + ", expiresIn=" + expiresIn + "]";
  }
}
