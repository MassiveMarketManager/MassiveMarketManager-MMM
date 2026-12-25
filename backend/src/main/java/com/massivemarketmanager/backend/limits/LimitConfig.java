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
          // Set for sign-in only. If the cookie is not for the address in the body, SignInGuard counts it.
          boolean paidByDevice = request.getAttribute(RequestLimitFilter.DEVICE) != null;
          // Set for refreshing and signing out only.
          boolean paidBySession = request.getAttribute(RequestLimitFilter.SESSION) != null;
          if (limited != null && !paidByDevice && !paidBySession) {
            String client = ClientAddress.of(request);
            // The path was spelled in a way RequestLimitFilter did not recognise, and an account paid.
            if (request.getAttribute(RequestLimitFilter.ACCOUNT) != null) {
              limiter.take(client, Limit.ALL_REQUESTS);
            }
            limiter.take(client, limited.value());
          }
        }
        return true;
      }
    });
  }
}
