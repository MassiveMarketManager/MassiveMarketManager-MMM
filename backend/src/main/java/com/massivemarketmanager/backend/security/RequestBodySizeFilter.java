package com.massivemarketmanager.backend.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Duration;
import org.jspecify.annotations.NonNull;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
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
 *
 * <p>Bodies of any other type than JSON are refused unread (415). Nothing here accepts them, and forms
 * and multipart uploads do not pass through the bounds below: Tomcat and Spring read them by
 * themselves, without a limit of time and before the limits per client.
 *
 * <p>Also bounds the time a body may take. Tomcat gives up on a client that sends nothing for
 * {@code server.tomcat.connection-timeout}; one that sends a byte now and then would get around it.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 1) // after RequestLimitFilter
public class RequestBodySizeFilter extends OncePerRequestFilter {

  static final int MAX_BODY_BYTES = 8 * 1024;
  static final Duration MAX_BODY_TIME = Duration.ofSeconds(10);

  private final Duration maxBodyTime;

  @Autowired
  public RequestBodySizeFilter() {
    this(MAX_BODY_TIME);
  }

  RequestBodySizeFilter(Duration maxBodyTime) {
    this.maxBodyTime = maxBodyTime;
  }

  @Override
  protected void doFilterInternal(@NonNull HttpServletRequest request, @NonNull HttpServletResponse response,
      @NonNull FilterChain chain) throws ServletException, IOException {
    boolean hasBody = request.getContentLengthLong() > 0 || request.getHeader(HttpHeaders.TRANSFER_ENCODING) != null;
    if (hasBody && !isJson(request.getContentType())) {
      response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store"); // Spring Security adds it only later
      response.setStatus(HttpStatus.UNSUPPORTED_MEDIA_TYPE.value());
      return;
    }
    if (request.getContentLengthLong() > MAX_BODY_BYTES) {
      response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
      response.sendError(HttpStatus.PAYLOAD_TOO_LARGE.value());
      return;
    }
    chain.doFilter(new LimitedBodyRequest(request, maxBodyTime), response);
  }

  private static boolean isJson(String contentType) {
    if (contentType == null) {
      return false;
    }
    int end = contentType.indexOf(';');
    return (end < 0 ? contentType : contentType.substring(0, end)).strip().equalsIgnoreCase(MediaType.APPLICATION_JSON_VALUE);
  }

  private static final class LimitedBodyRequest extends HttpServletRequestWrapper {
    private final long maxNanos;

    LimitedBodyRequest(HttpServletRequest request, Duration maxTime) {
      super(request);
      maxNanos = maxTime.toNanos();
    }

    @Override
    public ServletInputStream getInputStream() throws IOException {
      ServletInputStream in = super.getInputStream();
      return new ServletInputStream() {
        private final long started = System.nanoTime();
        private long read;

        private void check(int count) throws IOException {
          read += Math.max(count, 0);
          if (read > MAX_BODY_BYTES) {
            throw new IOException("Request body too large");
          }
          if (System.nanoTime() - started > maxNanos) {
            throw new IOException("Request body took too long");
          }
        }

        @Override
        public int read() throws IOException {
          int b = in.read();
          check(b >= 0 ? 1 : 0);
          return b;
        }

        @Override
        public int read(byte[] buf, int off, int len) throws IOException {
          int n = in.read(buf, off, len);
          check(n);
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
