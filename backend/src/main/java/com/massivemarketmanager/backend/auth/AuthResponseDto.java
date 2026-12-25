package com.massivemarketmanager.backend.auth;

import com.massivemarketmanager.backend.user.UserSummaryDto;

public record AuthResponseDto(
        String accessToken,      // JWT
        String tokenType,        // "Bearer"
        long expiresIn,          // сек
        long sessionEndsIn,      // seconds until the session ends, whatever happens
        long inactiveAfter,      // seconds without activity after which it ends earlier
        UserSummaryDto user
) {
  /** Never prints the token. */
  @Override
  public String toString() {
    return "AuthResponseDto[accessToken=<redacted>, tokenType=" + tokenType + ", expiresIn=" + expiresIn + "]";
  }
}
