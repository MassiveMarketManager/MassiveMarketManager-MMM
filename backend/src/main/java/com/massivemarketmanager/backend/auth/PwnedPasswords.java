package com.massivemarketmanager.backend.auth;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.regex.Pattern;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.client.ClientHttpRequestExecution;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.security.web.authentication.password.HaveIBeenPwnedRestApiPasswordChecker;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

/**
 * Asks Have I Been Pwned whether a password is in a known breach. Only the first 5 characters of
 * its SHA-1 leave the server; hundreds of passwords share them, and the comparison happens here.
 * The answer is padded, so its size does not hint at the prefix either.
 *
 * <p>If the service does not answer in time the password counts as not found, so an outage there
 * does not stop anyone from confirming an account; {@link PasswordBlocklist} has been applied by
 * then. Spring's checker alone would do the same with an unthrottled stack trace per request and no
 * timeout, hence the interceptor.
 */
@Slf4j
@Component
class PwnedPasswords {

  private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(1);
  private static final Duration READ_TIMEOUT = Duration.ofSeconds(2);
  /** One line of an answer: the rest of a SHA-1 and how often it was seen (0 = padding). */
  private static final Pattern LINE = Pattern.compile("[0-9A-F]{35}:\\d+");
  /** Real answers are around 80 KB. */
  private static final int MAX_ANSWER_BYTES = 1024 * 1024;

  private final HaveIBeenPwnedRestApiPasswordChecker checker = new HaveIBeenPwnedRestApiPasswordChecker();
  private final ThrottledWarning unavailable =
      new ThrottledWarning(log, "Breached-password service unavailable; only the local list was applied");

  PwnedPasswords(@Value("${app.auth.pwned-passwords-url:https://api.pwnedpasswords.com/range/}") String url) {
    var factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
        .connectTimeout(CONNECT_TIMEOUT).followRedirects(HttpClient.Redirect.NEVER).build());
    factory.setReadTimeout(READ_TIMEOUT);
    checker.setRestClient(RestClient.builder()
        .baseUrl(url)
        .defaultHeader("Add-Padding", "true")
        .requestFactory(factory)
        .requestInterceptor(this::answerOrNothing)
        .build());
  }

  boolean contains(String password) {
    return checker.check(Passwords.normalize(password)).isCompromised();
  }

  /** Every failure becomes an empty answer; the log gets the kind of failure, not the request. */
  private ClientHttpResponse answerOrNothing(HttpRequest request, byte[] body, ClientHttpRequestExecution execution) {
    try (var response = execution.execute(request, body)) {
      if (response.getStatusCode().value() != HttpStatus.OK.value()) {
        unavailable.occurred("HTTP " + response.getStatusCode().value());
        return new Answer(new byte[0]);
      }
      byte[] answer = response.getBody().readNBytes(MAX_ANSWER_BYTES);
      if (answer.length == MAX_ANSWER_BYTES || !isHashList(answer)) {
        unavailable.occurred("unusable answer");
        return new Answer(new byte[0]);
      }
      return new Answer(answer);
    } catch (IOException e) {
      unavailable.occurred(e.getClass().getSimpleName());
      return new Answer(new byte[0]);
    }
  }

  /** Padding guarantees hundreds of lines: an empty, cut off or foreign page is not a "no". */
  private static boolean isHashList(byte[] answer) {
    String text = new String(answer, StandardCharsets.US_ASCII);
    return !text.isBlank() && text.lines().allMatch(line -> LINE.matcher(line).matches());
  }

  private record Answer(byte[] bytes) implements ClientHttpResponse {
    @Override
    public HttpStatusCode getStatusCode() {
      return HttpStatus.OK;
    }

    @Override
    public String getStatusText() {
      return "OK";
    }

    @Override
    public HttpHeaders getHeaders() {
      var headers = new HttpHeaders();
      headers.set(HttpHeaders.CONTENT_TYPE, "text/plain;charset=UTF-8");
      headers.setContentLength(bytes.length);
      return headers;
    }

    @Override
    public InputStream getBody() {
      return new ByteArrayInputStream(bytes);
    }

    @Override
    public void close() {
      // nothing held
    }
  }
}
