package com.massivemarketmanager.backend.auth;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.security.web.csrf.CsrfTokenRepository;
import org.springframework.security.web.csrf.CsrfTokenRequestHandler;
import org.springframework.security.web.csrf.DefaultCsrfToken;

/**
 * Tells Spring Security where the CSRF token is: expected in the cookie {@link SessionCookies#CSRF}, and
 * the same value in the header. Another site can neither read the cookie nor add the header.
 *
 * <p>Never writes a cookie. Only sign-in, refresh and sign-out do that (AuthController); Spring would
 * also send a new token with a refusal and delete it at a path of its own.
 */
public class CsrfCookie implements CsrfTokenRepository, CsrfTokenRequestHandler {

  public static final String HEADER = "X-CSRF-Token";

  /** What {@link SecureTokens#generate} makes. Nothing short can be guessed, and an empty one is no error 500. */
  private static final Pattern FORMAT = Pattern.compile("[A-Za-z0-9_-]{43}");

  /** Null refuses the request. */
  @Override
  public CsrfToken loadToken(HttpServletRequest request) {
    String value = SessionCookies.valueOf(request, SessionCookies.CSRF);
    return value != null && FORMAT.matcher(value).matches() ? token(value) : null;
  }

  /** Compared with the header if there is no cookie; sent to nobody, so nothing matches it. */
  @Override
  public CsrfToken generateToken(HttpServletRequest request) {
    return token(SecureTokens.generate());
  }

  @Override
  public void saveToken(CsrfToken token, HttpServletRequest request, HttpServletResponse response) {
    // see the class comment
  }

  @Override
  public void handle(HttpServletRequest request, HttpServletResponse response, Supplier<CsrfToken> token) {
    // No page is rendered here that would need the token.
  }

  /** Only the header: Spring would also accept a parameter, and a URL ends up in logs. */
  @Override
  public String resolveCsrfTokenValue(HttpServletRequest request, CsrfToken token) {
    return request.getHeader(HEADER);
  }

  private static CsrfToken token(String value) {
    return new DefaultCsrfToken(HEADER, "_csrf", value);
  }
}
