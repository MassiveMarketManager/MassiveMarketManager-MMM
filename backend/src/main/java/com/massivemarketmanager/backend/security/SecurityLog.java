package com.massivemarketmanager.backend.security;

import com.massivemarketmanager.backend.auth.RefreshTokenReused;
import com.massivemarketmanager.backend.auth.RefreshTokenSigner;
import com.massivemarketmanager.backend.auth.ThrottledWarning;
import com.massivemarketmanager.backend.limits.ClientAddress;
import com.massivemarketmanager.backend.limits.RequestLimitFilter;
import jakarta.annotation.PreDestroy;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Clock;
import java.time.temporal.ChronoUnit;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * The log of security events (#171), one line each. The format is read by others and described in
 * docs/backend/security_events.md: change both together.
 *
 * <p>Takes only enums, ids and the request, of which it uses nothing but {@link ClientAddress}. So no
 * text from a client can get into a line, and nobody can forge one. Keep it that way: no parameter of
 * type String, and never a password, a token, a hash of one or an e-mail address.
 *
 * <p>Never throws: a log that fails must not change an answer or undo anything. To be called after the
 * commit.
 *
 * <p>No Spring stereotype: SecurityConfig imports it, so whatever has the filters also has the log.
 */
@Slf4j
@RequiredArgsConstructor
public class SecurityLog {

  /** Part of the format, so it does not follow the name of the class. */
  static final String LOGGER = "security-events";

  /**
   * Clients counted separately, for each event: a flood of one event cannot hide the clients of another.
   * Without a bound, somebody with many addresses could fill the memory and the log.
   */
  static final int MAX_COUNTERS = 100;

  /** Unknown, does not apply, or all clients beyond {@link #MAX_COUNTERS}. */
  private static final String NONE = "-";

  private static final Logger EVENTS = LoggerFactory.getLogger(LOGGER);

  public enum Event {
    REGISTRATION, EMAIL_VERIFICATION, SIGN_IN, TOKEN_REFRESH, TOKEN_REUSED, SIGN_OUT, ACCESS_TOKEN_REJECTED,
    CSRF_REFUSED
  }

  public enum Reason {
    // The same names as the codes of the AuthExceptions (AuthController).
    INVALID_CREDENTIALS, ACCOUNT_BLOCKED, ACCOUNT_DELETED,
    INVALID_LINK, INVALID_LINK_OR_EMAIL, LINK_EXPIRED, ALREADY_CONFIRMED, PASSWORD_COMPROMISED,
    INVALID_REFRESH_TOKEN, REFRESH_TOKEN_ALREADY_EXCHANGED, INVALID_INACTIVITY,
    /** A code that is missing here. */
    OTHER,

    /** The pause after wrong passwords from this client for one e-mail address. */
    SIGN_IN_PAUSED,
    /** The budget of wrong passwords over all addresses is used up: looks like guessing across accounts. */
    WRONG_PASSWORD_LIMIT,

    BUSY, ERROR, SIGN_UP_CLOSED, ALL_SESSIONS_ENDED, EXPIRED, INVALID, MISSING, SESSION_OVER
  }

  private record Counter(Reason reason, String client) {
  }

  private final Clock clock;
  private final ThrottledWarning failed = new ThrottledWarning(log, "A security event was not logged");
  private Map<Event, Map<Counter, Long>> counts = new EnumMap<>(Event.class);

  /** User and session are null if they are not known without asking the database. */
  public void success(Event event, Long user, Long session, HttpServletRequest request) {
    guarded(() -> write(event, null, user, session, clientOf(request), 1));
  }

  /** User and session are null if they are not known without asking the database. */
  public void failure(Event event, Reason reason, Long user, Long session, HttpServletRequest request) {
    guarded(() -> write(event, reason, user, session, clientOf(request), 1));
  }

  /**
   * For a failure that anybody can cause in large numbers, without an account or a genuine token: one line
   * per minute for each client and reason, with the number.
   */
  public void count(Event event, Reason reason, HttpServletRequest request) {
    guarded(() -> add(event, new Counter(reason, clientOf(request))));
  }

  /** Published in the thread of the request (TokenServiceImpl), after the sessions were ended. */
  @EventListener
  void on(RefreshTokenReused event) {
    guarded(() -> {
      var request = RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes current
          ? current.getRequest() : null;
      Long session = request != null
          && request.getAttribute(RequestLimitFilter.REFRESH_TOKEN) instanceof RefreshTokenSigner.Genuine token
          ? token.sessionId() : null;
      write(Event.TOKEN_REUSED, Reason.ALL_SESSIONS_ENDED, event.userId(), session, clientOf(request), 1);
    });
  }

  /** By the clock and not by the next request, which may never come; and at shutdown. */
  @Scheduled(fixedRateString = "PT1M", initialDelayString = "PT1M")
  @PreDestroy
  public void writeCounts() {
    // Taken before anything is written: a line that fails is lost, but no other one is, and none comes twice.
    takeCounts().forEach((event, counters) -> counters.forEach((counter, count) ->
        guarded(() -> write(event, counter.reason(), null, null, counter.client(), count))));
  }

  private synchronized void add(Event event, Counter counter) {
    var counters = counts.computeIfAbsent(event, _ -> new LinkedHashMap<>());
    // The common counters come on top, but only once the others are full: they never take a place.
    boolean separately = counters.size() < MAX_COUNTERS || counters.containsKey(counter);
    counters.merge(separately ? counter : new Counter(counter.reason(), NONE), 1L, Long::sum);
  }

  private synchronized Map<Event, Map<Counter, Long>> takeCounts() {
    var taken = counts;
    counts = new EnumMap<>(Event.class);
    return taken;
  }

  private void write(Event event, Reason reason, Long user, Long session, String client, long count) {
    EVENTS.info("at={} event={} outcome={} reason={} user={} session={} client={} count={}",
        clock.instant().truncatedTo(ChronoUnit.SECONDS), event, reason == null ? "SUCCESS" : "FAILURE",
        orNone(reason), orNone(user), orNone(session), client, count);
  }

  private static Object orNone(Object value) {
    return value == null ? NONE : value;
  }

  private static String clientOf(HttpServletRequest request) {
    return request == null ? ClientAddress.UNKNOWN : ClientAddress.of(request);
  }

  private void guarded(Runnable work) {
    try {
      work.run();
    } catch (RuntimeException e) {
      try {
        failed.occurred(e.getClass().getSimpleName());
      } catch (RuntimeException _) {
        // The ordinary log does not work either.
      }
    }
  }
}
