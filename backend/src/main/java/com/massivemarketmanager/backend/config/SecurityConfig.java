package com.massivemarketmanager.backend.config;

import com.massivemarketmanager.backend.auth.CsrfCookie;
import com.massivemarketmanager.backend.auth.SessionCookies;
import com.massivemarketmanager.backend.security.JwtTokenFilter;
import com.massivemarketmanager.backend.security.SecurityLog;
import com.massivemarketmanager.backend.security.SecurityLog.Event;
import com.massivemarketmanager.backend.security.SecurityLog.Reason;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.security.web.access.AccessDeniedHandlerImpl;
import org.springframework.security.web.csrf.CsrfException;
import org.springframework.security.web.csrf.MissingCsrfTokenException;
import org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter;
import org.springframework.security.web.authentication.HttpStatusEntryPoint;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;

/**
 * Before adding "sign in with ..." (OAuth 2.0 / OpenID Connect), read
 * docs/backend/oauth_sign_in_rules.md: linking a provider to an account the wrong way lets others
 * take the account over.
 */
@Configuration
@Import(SecurityLog.class)
@RequiredArgsConstructor
public class SecurityConfig {

  /**
   * What a page may load and where it may connect: only our own origin, and scripts only from files. A
   * second line of defence if somebody gets their own HTML into a page. Styles may be inline, because the
   * charts and the toasts write them; "data:" is for small icons that the build puts into the code.
   */
  static final String CONTENT_SECURITY_POLICY = String.join("; ",
      "default-src 'none'",
      "script-src 'self'",
      "style-src 'self' 'unsafe-inline'",
      "img-src 'self' data:",
      "font-src 'self'",
      "connect-src 'self'",
      "form-action 'self'",
      "base-uri 'none'",
      "frame-ancestors 'none'");

  private final JwtTokenFilter jwtTokenFilter;
  private final SecurityLog securityLog;
  private final AccessDeniedHandler defaultAnswer = new AccessDeniedHandlerImpl();

  @Bean
  public SecurityFilterChain securityFilterChain(HttpSecurity http) {
    var csrfCookie = new CsrfCookie();
    var sessionEndpoints = PathPatternRequestMatcher.withDefaults().matcher(SessionCookies.PATH + "/**");
    http
        // Another site can make a browser send a request, but only with what the browser adds by itself:
        // cookies. Only the session endpoints are authenticated by one, so only they need a CSRF token.
        // "Authorization: Bearer" is added by our own script. Nobody can be signed in from another site
        // either: sign-in accepts only JSON (RequestBodySizeFilter), and before sending JSON to another
        // site a browser asks whether it may (CorsConfig).
        .csrf(csrf -> csrf
                .csrfTokenRepository(csrfCookie)
                .csrfTokenRequestHandler(csrfCookie)
                // Matched on the decoded path, as Spring MVC does it. OPTIONS is that question of the browser.
                .requireCsrfProtectionMatcher(request ->
                        !HttpMethod.OPTIONS.matches(request.getMethod()) && sessionEndpoints.matches(request))
        )
        .sessionManagement(sm -> sm.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
        .headers(h -> h
                // No Referer to other sites: pages such as the sign-up confirmation handle secret tokens.
                .referrerPolicy(rp -> rp.policy(ReferrerPolicyHeaderWriter.ReferrerPolicy.NO_REFERRER))
                .contentSecurityPolicy(csp -> csp.policyDirectives(CONTENT_SECURITY_POLICY)))
        // A request without a valid token gets 401 (not 403), so a client can tell "sign in or
        // refresh" from "not allowed".
        .exceptionHandling(eh -> eh.authenticationEntryPoint(new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED))
                .accessDeniedHandler(this::accessDenied))
        .authorizeHttpRequests(auth -> auth
                // The current user needs a token; listed before the public /api/auth/** endpoints.
                .requestMatchers("/api/auth/me").authenticated()
                .requestMatchers("/api/auth/**").permitAll()
                // Only reachable when springdoc is enabled (dev); otherwise these paths return 404.
                .requestMatchers("/v3/api-docs/**", "/swagger-ui/**", "/swagger-ui.html").permitAll()
                // Spring Boot serves webjars itself, independent of the springdoc switches.
                .requestMatchers("/webjars/**").denyAll()
                .requestMatchers("/api/**").authenticated()
                // Health only; it is served on the loopback management port (application.properties).
                // Any other actuator path stays closed even if more endpoints get exposed later.
                .requestMatchers("/actuator/health").permitAll()
                .requestMatchers("/actuator/**").denyAll()
                .anyRequest().permitAll()
        )
        .addFilterBefore(jwtTokenFilter, UsernamePasswordAuthenticationFilter.class);

    return http.build();
  }

  /** Answers as Spring Security does by default; only a refusal because of the CSRF token is logged. */
  private void accessDenied(HttpServletRequest request, HttpServletResponse response, AccessDeniedException e)
      throws IOException, ServletException {
    if (e instanceof CsrfException) {
      // Missing: no usable cookie. Invalid: the header is not the one of the cookie.
      securityLog.count(Event.CSRF_REFUSED, e instanceof MissingCsrfTokenException ? Reason.MISSING : Reason.INVALID,
          request);
    }
    defaultAnswer.handle(request, response, e);
  }
}
