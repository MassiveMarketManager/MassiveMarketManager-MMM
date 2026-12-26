package com.massivemarketmanager.backend.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.massivemarketmanager.backend.BackendApplication;
import com.massivemarketmanager.backend.PostgresTestDatabase;
import com.massivemarketmanager.backend.limits.MutableClock;
import com.massivemarketmanager.backend.security.SecurityLog;
import com.massivemarketmanager.backend.security.SecurityLogLines;
import com.massivemarketmanager.backend.user.UserRepository;
import jakarta.servlet.http.Cookie;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * The whole application with its real settings and PostgreSQL, from the sign-up to the sign-out (#171):
 * which security events are logged, and that the output of the whole run holds no secret and no address.
 * Only the mails are not sent, and the time is moved by the test.
 */
@SpringBootTest(classes = BackendApplication.class)
@AutoConfigureMockMvc
@Import(SecurityLogPostgresTest.Time.class)
@TestPropertySource(locations = "file:src/main/resources/application.properties",
    properties = {"JWT_SECRET=dGhlIHNlY3JldCBvZiB0aGUgdGVzdHMsIDMyIGJ5dGVzIQ==", "SPRING_MAIL_USERNAME=none",
        "SPRING_MAIL_PASSWORD=none", "app.auth.public-sign-up=open",
        "app.auth.mail-outbox-poll=PT24H"}) // the worker is run by hand
@ExtendWith(OutputCaptureExtension.class)
class SecurityLogPostgresTest extends PostgresTestDatabase {

  private static final String CLIENT = "203.0.113.7";
  private static final String PASSWORD = "four pears in the snow";
  private static final String WRONG = "five plums in the rain";

  @TestConfiguration
  static class Time {
    @Bean
    @Primary
    MutableClock testClock() {
      return new MutableClock();
    }
  }

  @Autowired MockMvc mvc;
  @Autowired MutableClock clock;
  @Autowired AuthMailWorker worker;
  @Autowired UserRepository users;
  @Autowired RefreshTokenSigner signer;
  @Autowired SecurityLog securityLog;
  @MockitoBean MailService mail;
  @MockitoBean PwnedPasswords pwned; // no network in tests

  @RegisterExtension final SecurityLogLines lines = new SecurityLogLines();

  private final List<String> secrets = new ArrayList<>(List.of(PASSWORD, WRONG));

  private MockHttpServletResponse send(MockHttpServletRequestBuilder request) throws Exception {
    MvcResult result = mvc.perform(request.with(r -> {
      r.setRemoteAddr(CLIENT);
      return r;
    })).andReturn();
    if (result.getRequest().isAsyncStarted()) {
      result.getAsyncResult(5_000);
      result = mvc.perform(asyncDispatch(result)).andReturn();
    }
    var response = result.getResponse();
    for (Cookie cookie : response.getCookies()) {
      if (!cookie.getValue().isEmpty()) {
        secret(cookie.getValue());
      }
    }
    return response;
  }

  private void secret(String value) {
    secrets.add(value);
    secrets.add(SecureTokens.sha256Hex(value));
  }

  private MockHttpServletResponse sendJson(String path, String body, Cookie... cookies) throws Exception {
    var request = post(path).contentType(MediaType.APPLICATION_JSON).content(body);
    for (Cookie cookie : cookies) {
      request.cookie(cookie);
      if (cookie.getName().equals(SessionCookies.CSRF)) {
        request.header(CsrfCookie.HEADER, cookie.getValue());
      }
    }
    return send(request);
  }

  private MockHttpServletResponse signIn(String email, String password) throws Exception {
    return sendJson("/api/auth/sign-in", "{\"email\":\"" + email + "\",\"password\":\"" + password + "\"}");
  }

  private MockHttpServletResponse session(String path, MockHttpServletResponse signedIn) throws Exception {
    return sendJson("/api/auth/session/" + path, "{\"inactiveSeconds\":0}", signedIn.getCookie(SessionCookies.REFRESH),
        signedIn.getCookie(SessionCookies.CSRF));
  }

  private long sessionOf(MockHttpServletResponse signedIn) {
    return signer.read(signedIn.getCookie(SessionCookies.REFRESH).getValue()).orElseThrow().sessionId();
  }

  private String accessToken(MockHttpServletResponse signedIn) throws Exception {
    String token = signedIn.getContentAsString().replaceFirst(".*\"accessToken\":\"([^\"]+)\".*", "$1");
    secret(token);
    return token;
  }

  private static String line(String event, String reason, Object user, Object session) {
    return "event=" + event + " outcome=" + (reason.equals("-") ? "SUCCESS" : "FAILURE") + " reason=" + reason
        + " user=" + user + " session=" + session + " client=" + CLIENT + " count=1";
  }

  @Test
  void fromTheSignUpToTheSignOut(CapturedOutput output) throws Exception {
    String email = "events-" + System.nanoTime() + "@example.com";
    secrets.add(email);

    assertThat(sendJson("/api/auth/sign-up", "{\"email\":\"" + email + "\"}").getStatus()).isEqualTo(202);
    worker.sendDue();
    var link = ArgumentCaptor.forClass(String.class);
    verify(mail).sendEmailVerification(eq(email), link.capture());
    secret(link.getValue());
    assertThat(sendJson("/api/auth/verify", "{\"token\":\"" + link.getValue() + "\",\"email\":\"" + email
        + "\",\"password\":\"" + PASSWORD + "\"}").getStatus()).isEqualTo(204);
    long user = users.findByEmail(email).orElseThrow().getId();

    assertThat(signIn(email, WRONG).getStatus()).isEqualTo(401);
    var first = signIn(email, PASSWORD);
    assertThat(first.getStatus()).isEqualTo(200);
    long firstSession = sessionOf(first);
    assertThat(session("refresh", first).getStatus()).isEqualTo(200);
    clock.advance(Duration.ofMinutes(1));
    assertThat(session("refresh", first).getStatus()).isEqualTo(401); // the old token again: all sessions end
    assertThat(send(get("/api/users/me").header("Authorization", "Bearer " + accessToken(first))).getStatus())
        .isEqualTo(401);

    var second = signIn(email, PASSWORD);
    assertThat(second.getStatus()).isEqualTo(200);
    long secondSession = sessionOf(second);
    assertThat(session("logout", second).getStatus()).isEqualTo(204);
    securityLog.writeCounts();

    assertThat(lines.withoutTime()).containsExactly(
        line("REGISTRATION", "-", user, "-"),
        line("EMAIL_VERIFICATION", "-", user, "-"),
        line("SIGN_IN", "-", user, firstSession),
        line("TOKEN_REFRESH", "-", user, firstSession),
        line("TOKEN_REUSED", "ALL_SESSIONS_ENDED", user, firstSession),
        line("SIGN_IN", "-", user, secondSession),
        line("SIGN_OUT", "-", user, secondSession),
        // Counted, so written at the end.
        line("SIGN_IN", "INVALID_CREDENTIALS", user, "-"),
        line("TOKEN_REFRESH", "INVALID_REFRESH_TOKEN", user, firstSession),
        line("ACCESS_TOKEN_REJECTED", "SESSION_OVER", user, firstSession));
    assertThat(output.getAll()).contains("security-events").doesNotContain(secrets.toArray(String[]::new));
  }
}
