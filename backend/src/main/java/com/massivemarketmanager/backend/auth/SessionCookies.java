package com.massivemarketmanager.backend.auth;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import org.springframework.http.ResponseCookie;

/**
 * The two cookies of a session (#103): the refresh token, unreadable for scripts, and the CSRF token,
 * which a script has to copy into a header ({@link CsrfCookie}).
 *
 * <p>Both live until the end of the session, longer than the refresh token, which ends after an hour
 * without activity. That extends nothing, the database decides. But if the browser dropped the old
 * token, a stolen one that somebody keeps exchanging would never be noticed: only the old one coming
 * back shows it (TokenServiceImpl).
 */
public final class SessionCookies {

  /** "__Secure-": browsers accept it only with Secure. "__Host-" would need the path "/". */
  public static final String REFRESH = "__Secure-mmm_refresh";

  /** "__Host-": browsers accept it only from this very host, so no subdomain can set its own value. */
  public static final String CSRF = "__Host-mmm_csrf";

  /** The refresh token is sent only to the endpoints below this path. */
  public static final String PATH = "/api/auth/session";

  private SessionCookies() {
  }

  /** @param left until the end of the session */
  static List<ResponseCookie> of(String refreshToken, String csrfToken, Duration left) {
    // Not 0, which would delete them: that is for signing out only.
    return cookies(refreshToken, csrfToken, Duration.ofSeconds(Math.max(1, left.toSeconds())));
  }

  /** Deletes both. */
  static List<ResponseCookie> cleared() {
    return cookies("", "", Duration.ZERO);
  }

  private static List<ResponseCookie> cookies(String refreshToken, String csrfToken, Duration maxAge) {
    return List.of(
        ResponseCookie.from(REFRESH, refreshToken)
            .httpOnly(true).secure(true).sameSite("Strict").path(PATH).maxAge(maxAge).build(),
        ResponseCookie.from(CSRF, csrfToken)
            .secure(true).sameSite("Strict").path("/").maxAge(maxAge).build());
  }

  /** Null if the cookie is missing or sent twice: then one of them is not ours, and nobody knows which. */
  static String valueOf(HttpServletRequest request, String name) {
    List<String> values = valuesOf(request, name);
    return values.size() == 1 ? values.getFirst() : null;
  }

  /** The values of all cookies with this name, whoever has set them. */
  static List<String> valuesOf(HttpServletRequest request, String name) {
    Cookie[] cookies = request.getCookies();
    return cookies == null ? List.of()
        : Arrays.stream(cookies).filter(cookie -> cookie.getName().equals(name)).map(Cookie::getValue).toList();
  }
}
