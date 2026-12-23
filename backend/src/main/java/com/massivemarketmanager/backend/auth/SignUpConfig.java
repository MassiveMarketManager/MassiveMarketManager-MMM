package com.massivemarketmanager.backend.auth;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.jspecify.annotations.NonNull;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.Ordered;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Applies {@link RequiresPublicSignUp}: before the body is read, so the answer cannot depend on the
 * address, not even on whether it is one. Also before the sign-up limits: a visitor always learns the
 * real reason, and refused requests use up nothing. The overall limit per client has counted already.
 */
@Configuration
@Import(PublicSignUp.class)
@RequiredArgsConstructor
class SignUpConfig implements WebMvcConfigurer {

  private final PublicSignUp publicSignUp;

  @Override
  public void addInterceptors(InterceptorRegistry registry) {
    registry.addInterceptor(new HandlerInterceptor() {
      @Override
      public boolean preHandle(@NonNull HttpServletRequest request, @NonNull HttpServletResponse response,
          @NonNull Object handler) {
        if (!publicSignUp.isOpen() && handler instanceof HandlerMethod method
            && method.hasMethodAnnotation(RequiresPublicSignUp.class)) {
          throw new SignUpByInvitationException();
        }
        return true;
      }
    }).order(Ordered.HIGHEST_PRECEDENCE);
  }
}
