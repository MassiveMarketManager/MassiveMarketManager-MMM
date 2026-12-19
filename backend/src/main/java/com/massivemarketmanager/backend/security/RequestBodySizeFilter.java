package com.massivemarketmanager.backend.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.jspecify.annotations.NonNull;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Bounds the request body of every request. The only endpoints with a body are the auth endpoints
 * (a few hundred bytes, mostly unauthenticated); without a bound, anyone could make the server read
 * and parse megabytes of JSON before field validation even runs. A declared length over the limit
 * is rejected at once (413); a body without a declared length is cut off while reading.
 *
 * <p>Applies to all paths on purpose: matching paths here would have to decode and normalise them
 * exactly like Spring MVC and Security do (a percent-encoded path once slipped past a prefix
 * check). An endpoint that needs larger bodies must be exempted explicitly, with its own limit.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class RequestBodySizeFilter extends OncePerRequestFilter {

  static final int MAX_BODY_BYTES = 8 * 1024;

  @Override
  protected void doFilterInternal(@NonNull HttpServletRequest request, @NonNull HttpServletResponse response,
      @NonNull FilterChain chain) throws ServletException, IOException {
    if (request.getContentLengthLong() > MAX_BODY_BYTES) {
      response.sendError(HttpStatus.PAYLOAD_TOO_LARGE.value());
      return;
    }
    chain.doFilter(new LimitedBodyRequest(request), response);
  }

  private static final class LimitedBodyRequest extends HttpServletRequestWrapper {
    LimitedBodyRequest(HttpServletRequest request) {
      super(request);
    }

    @Override
    public ServletInputStream getInputStream() throws IOException {
      ServletInputStream in = super.getInputStream();
      return new ServletInputStream() {
        private long read;

        @Override
        public int read() throws IOException {
          int b = in.read();
          if (b >= 0 && ++read > MAX_BODY_BYTES) {
            throw new IOException("Request body too large");
          }
          return b;
        }

        @Override
        public int read(byte[] buf, int off, int len) throws IOException {
          int n = in.read(buf, off, len);
          if (n > 0 && (read += n) > MAX_BODY_BYTES) {
            throw new IOException("Request body too large");
          }
          return n;
        }

        @Override
        public boolean isFinished() {
          return in.isFinished();
        }

        @Override
        public boolean isReady() {
          return in.isReady();
        }

        @Override
        public void setReadListener(ReadListener listener) {
          in.setReadListener(listener);
        }
      };
    }
  }
}
