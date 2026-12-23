package com.massivemarketmanager.backend.limits;

import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.jspecify.annotations.NonNull;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/** Applies {@link Limited}: after the method is found, before the request body is read. */
@Configuration
@EnableConfigurationProperties(LimitProps.class)
@RequiredArgsConstructor
public class LimitConfig implements WebMvcConfigurer {

  private final Limiter limiter;

  @Override
  public void addInterceptors(InterceptorRegistry registry) {
    registry.addInterceptor(new HandlerInterceptor() {
      @Override
      public boolean preHandle(@NonNull HttpServletRequest request, @NonNull HttpServletResponse response,
          @NonNull Object handler) {
        // An asynchronous answer (sign-up) passes here a second time.
        if (request.getDispatcherType() != DispatcherType.ASYNC && handler instanceof HandlerMethod method) {
          var limited = method.getMethodAnnotation(Limited.class);
          // Only sign-in: otherwise the cookie of an attacker's own account would lift other limits.
          boolean paidByDevice = request.getAttribute(RequestLimitFilter.DEVICE) != null
              && limited != null && limited.value() == Limit.SIGN_IN;
          if (limited != null && !paidByDevice) {
            limiter.take(ClientAddress.of(request), limited.value());
          }
        }
        return true;
      }
    });
  }
}
