package com.massivemarketmanager.backend.config;

import com.massivemarketmanager.backend.security.JwtTokenFilter;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter;
import org.springframework.security.web.authentication.HttpStatusEntryPoint;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;

/**
 * Before adding "sign in with ..." (OAuth 2.0 / OpenID Connect), read
 * docs/backend/oauth_sign_in_rules.md: linking a provider to an account the wrong way lets others
 * take the account over.
 */
@Configuration
@RequiredArgsConstructor
public class SecurityConfig {

  private final JwtTokenFilter jwtTokenFilter;

  @Bean
  public SecurityFilterChain securityFilterChain(HttpSecurity http) {
    http
        .csrf(AbstractHttpConfigurer::disable)
        .sessionManagement(sm -> sm.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
        // No Referer to other sites: pages such as the sign-up confirmation handle secret tokens.
        .headers(h -> h.referrerPolicy(rp -> rp.policy(ReferrerPolicyHeaderWriter.ReferrerPolicy.NO_REFERRER)))
        // A request without a valid token gets 401 (not 403), so a client can tell "sign in or
        // refresh" from "not allowed".
        .exceptionHandling(eh -> eh.authenticationEntryPoint(new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED)))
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
}
