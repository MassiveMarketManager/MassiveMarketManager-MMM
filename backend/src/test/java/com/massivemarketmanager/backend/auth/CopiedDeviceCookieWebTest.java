package com.massivemarketmanager.backend.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.massivemarketmanager.backend.config.SecurityConfig;
import com.massivemarketmanager.backend.limits.KnownDevices;
import com.massivemarketmanager.backend.limits.Limiter;
import com.massivemarketmanager.backend.limits.SignInGuard;
import com.massivemarketmanager.backend.user.AccountStatus;
import com.massivemarketmanager.backend.user.CurrentUserService;
import com.massivemarketmanager.backend.user.User;
import com.massivemarketmanager.backend.user.UserMapperImpl;
import com.massivemarketmanager.backend.user.UserRepository;
import jakarta.servlet.http.Cookie;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.security.autoconfigure.SecurityAutoConfiguration;
import org.springframework.boot.security.autoconfigure.web.servlet.SecurityFilterAutoConfiguration;
import org.springframework.boot.security.autoconfigure.web.servlet.ServletWebSecurityAutoConfiguration;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionOperations;

/**
 * Somebody has copied one device cookie of the owner and sends requests with it that check no password for
 * the owner's account, so they never count as its wrong passwords. The owner's other device must still get
 * in, even from the same address and while sign-in is paused there. With the real filter, guard, service and
 * limits; only the database is replaced. New counters for every test.
 */
@WebMvcTest(controllers = AuthController.class)
@Import({SecurityConfig.class, AuthService.class, UserMapperImpl.class, CopiedDeviceCookieWebTest.Parts.class,
    Limiter.class, SignInGuard.class, KnownDevices.class, AccessTokens.class, RefreshTokenSigner.class})
@TestPropertySource(properties = "security.jwt.secret=dGhlIHNlY3JldCBvZiB0aGUgdGVzdHMsIDMyIGJ5dGVzIQ==")
@ImportAutoConfiguration({SecurityAutoConfiguration.class, ServletWebSecurityAutoConfiguration.class,
    SecurityFilterAutoConfiguration.class})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
class CopiedDeviceCookieWebTest {

  private static final String OWNER = "owner@example.com";
  private static final String PASSWORD = "four pears in the snow";
  private static final String WRONG = "five plums in the rain";

  @TestConfiguration
  static class Parts {
    @Bean
    Clock clock() {
      return Clock.systemUTC();
    }

    @Bean
    TransactionOperations transactions() {
      return TransactionOperations.withoutTransaction();
    }

    @Bean
    PasswordEncoder encoder() {
      return new BCryptPasswordEncoder(4);
    }
  }

  @Autowired MockMvc mvc;
  @Autowired PasswordEncoder encoder;
  @Autowired KnownDevices devices;

  @MockitoBean UserRepository users;
  @MockitoBean VerificationService verificationService;
  @MockitoBean TokenService tokenService;
  @MockitoBean CurrentUserService currentUserService;
  @MockitoBean AuthMailOutbox mails;

  private User owner;

  @BeforeEach
  void theOwnerHasAnAccount() {
    owner = User.builder().id(1L).email(OWNER).passwordHash(encoder.encode(PASSWORD))
        .accountStatus(AccountStatus.ACTIVE).build();
    when(users.findByEmail(any())).thenAnswer(inv ->
        OWNER.equals(inv.getArgument(0)) ? Optional.of(owner) : Optional.empty());
    when(tokenService.startSession(any())).thenAnswer(inv -> Optional.of(
        new TokenService.Tokens(new TokenService.AccessToken("a", Instant.now()), "r", Instant.now(), Duration.ofHours(1),
            inv.getArgument(0), 10)));
  }

  private Cookie cookieOf(User user) {
    return new Cookie(KnownDevices.COOKIE, devices.cookie(user).getValue());
  }

  private static String body(String email, String password) {
    return "{\"email\":\"" + email + "\",\"password\":\"" + password + "\"}";
  }

  /** Always from the same address. */
  private int signIn(String body, Cookie... cookies) throws Exception {
    return mvc.perform(post("/api/auth/sign-in").with(request -> {
      request.setRemoteAddr("203.0.113.7");
      request.setCookies(cookies);
      return request;
    }).contentType(MediaType.APPLICATION_JSON).content(body)).andReturn().getResponse().getStatus();
  }

  private void theOtherDeviceGetsInAfterAFloodOf(String body, Cookie copied) throws Exception {
    for (int i = 0; i < 5; i++) {
      assertThat(signIn(body(OWNER, WRONG))).isEqualTo(401);
    }
    assertThat(signIn(body(OWNER, PASSWORD))).as("paused").isEqualTo(429);

    for (int i = 0; i < 500; i++) { // more than the address has
      signIn(body, copied);
    }

    assertThat(signIn(body(OWNER, PASSWORD))).as("without a cookie").isEqualTo(429);
    Cookie other = cookieOf(owner);
    for (int i = 0; i < 5; i++) { // more than could come back meanwhile
      assertThat(signIn(body(OWNER, PASSWORD), other)).as("the other device").isEqualTo(200);
    }
  }

  @Test
  void unreadableRequestsWithOneCookieDoNotStopAnotherDevice() throws Exception {
    theOtherDeviceGetsInAfterAFloodOf("{nonsense", cookieOf(owner));
  }

  @Test
  void requestsForAnotherAddressDoNotStopAnotherDevice() throws Exception {
    theOtherDeviceGetsInAfterAFloodOf(body("somebody.else@example.com", WRONG), cookieOf(owner));
  }

  @Test
  void aCookieFromBeforeAPasswordChangeDoesNotStopAnotherDevice() throws Exception {
    Cookie old = cookieOf(User.builder().id(1L).email(OWNER).passwordHash("the hash before").build());
    theOtherDeviceGetsInAfterAFloodOf(body(OWNER, WRONG), old);
  }
}
