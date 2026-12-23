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
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

@Timeout(value = 20, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class RequestBodySizeFilterTest {

  /** A body that never ends: one byte, then a pause, and so on. */
  private static HttpServletRequest dripping(long pauseMillis) {
    return new HttpServletRequestWrapper(new MockHttpServletRequest("POST", "/any")) {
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
    var request = new MockHttpServletRequest("POST", "/any");
    request.setContent("{}".getBytes());
    new RequestBodySizeFilter().doFilter(request, new MockHttpServletResponse(),
        (wrapped, response) -> assertThat(wrapped.getInputStream().readAllBytes()).hasSize(2));
  }
}
