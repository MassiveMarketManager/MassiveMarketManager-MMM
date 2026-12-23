package com.massivemarketmanager.backend.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import java.io.IOException;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

@Timeout(value = 20, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class RequestBodySizeFilterTest {

  private static MockHttpServletRequest json() {
    var request = new MockHttpServletRequest("POST", "/any");
    request.setContentType("application/json;charset=UTF-8");
    return request;
  }

  /** A body that never ends: one byte, then a pause, and so on. */
  private static HttpServletRequest dripping(long pauseMillis) {
    return new HttpServletRequestWrapper(json()) {
      @Override
      public ServletInputStream getInputStream() {
        return new ServletInputStream() {
          @Override
          public int read() throws IOException {
            try {
              Thread.sleep(pauseMillis);
            } catch (InterruptedException e) {
              throw new IOException(e);
            }
            return ' ';
          }

          @Override
          public int read(byte[] buffer, int offset, int length) throws IOException {
            buffer[offset] = (byte) read(); // what has arrived, like Tomcat
            return 1;
          }

          @Override
          public boolean isFinished() {
            return false;
          }

          @Override
          public boolean isReady() {
            return true;
          }

          @Override
          public void setReadListener(ReadListener listener) {
            throw new UnsupportedOperationException();
          }
        };
      }
    };
  }

  /** Tomcat's timeout starts again with every byte, so a slow sender would never be dropped. */
  @Test
  void aBodyThatDripsInIsCutOff() {
    var filter = new RequestBodySizeFilter(Duration.ofMillis(200));

    long started = System.nanoTime();
    assertThatThrownBy(() -> filter.doFilter(dripping(20), new MockHttpServletResponse(),
        (request, response) -> request.getInputStream().readAllBytes())).hasMessage("Request body took too long");
    assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(3));
  }

  @Test
  void anEndlessBodyWithoutADeclaredLengthIsCutOffBySize() {
    var filter = new RequestBodySizeFilter(Duration.ofSeconds(30));

    assertThatThrownBy(() -> filter.doFilter(dripping(0), new MockHttpServletResponse(),
        (request, response) -> request.getInputStream().readAllBytes())).hasMessage("Request body too large");
  }

  @Test
  void anOrdinaryBodyPasses() throws Exception {
    var request = json();
    request.setContent("{}".getBytes());
    new RequestBodySizeFilter().doFilter(request, new MockHttpServletResponse(),
        (wrapped, response) -> assertThat(wrapped.getInputStream().readAllBytes()).hasSize(2));
  }

  /** Tomcat and Spring read these without our bounds, some of them before any limit per client. */
  @ParameterizedTest
  @NullSource
  @ValueSource(strings = {"application/x-www-form-urlencoded", "multipart/form-data; boundary=b", "multipart/form-data",
      "multipart/mixed", "text/plain", "application/jsonp", "nonsense", ""})
  void bodiesOfOtherTypesAreRefusedUnread(String type) throws Exception {
    for (boolean chunked : new boolean[] {false, true}) {
      var request = new MockHttpServletRequest("POST", "/any") {
        @Override
        public ServletInputStream getInputStream() {
          throw new AssertionError("read");
        }

        @Override
        public long getContentLengthLong() {
          return chunked ? -1 : 100;
        }
      };
      if (chunked) {
        request.addHeader("Transfer-Encoding", "chunked");
      }
      request.setContentType(type);
      var response = new MockHttpServletResponse();

      new RequestBodySizeFilter().doFilter(request, response, (_, _) -> {
        throw new AssertionError("passed on");
      });

      assertThat(response.getStatus()).isEqualTo(415);
    }
  }

  @Test
  void requestsWithoutABodyNeedNoType() throws Exception {
    var passed = new java.util.concurrent.atomic.AtomicBoolean();
    new RequestBodySizeFilter().doFilter(new MockHttpServletRequest("GET", "/any"), new MockHttpServletResponse(),
        (_, _) -> passed.set(true));
    assertThat(passed).isTrue();
  }
}
