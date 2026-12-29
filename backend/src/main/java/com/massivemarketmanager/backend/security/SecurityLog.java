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
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Stream;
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
 * <p>Takes only enums, ids and the request, of which it uses the {@link ClientAddress} and, for a reuse,
 * the session id of the genuine refresh cookie. So no text from a client can get into a line, and nobody
 * can forge one. Keep it that way: no parameter of type String, and never a password, a token, a hash of
 * one or an e-mail address. The lines are personal data all the same: a client address next to a user id.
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
   * Counters of each {@link Group}. Bounds the memory and the lines per minute; that matters more than
   * the details of very many clients in the same minute.
   */
  static final int MAX_COUNTERS = 100;

  /**
   * Of these, how many one user and one IPv6 /48 can have in detail: enough for a few devices, and most
   * places stay free for others. The rest is added up, see {@link Counter#wider}.
   */
  static final int MAX_SHARE = 5;

  /** Unknown, does not apply, or all that found no place in {@link #MAX_COUNTERS}. */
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

    /** The pause after wrong passwords from this client, or from its IPv6 network, for one e-mail address. */
    SIGN_IN_PAUSED,
    /** The budget of wrong passwords over all addresses is used up: looks like guessing across accounts. */
    WRONG_PASSWORD_LIMIT,

    /** The password was right, but the account changed during the sign-in. The client gets the answer of BUSY. */
    ACCOUNT_CHANGED,

    BUSY, ERROR, SIGN_UP_CLOSED, ALL_SESSIONS_ENDED, EXPIRED, INVALID, MISSING, SESSION_OVER
  }

  /** Has places of its own. Events with and without a known user are apart, also if the reason is the same. */
  private record Group(Event event, Reason reason, boolean userKnown) {
  }

  private record Counter(Long user, Long session, String client) {

    static final Counter COMMON = new Counter(null, null, NONE);

    /** The user as a whole, and the /48 as a whole; the more useful one first. */
    List<Counter> wider() {
      String network = ClientAddress.networkOf(client);
      return Stream.of(user == null ? null : new Counter(user, null, NONE),
          network == null ? null : new Counter(null, null, network)).filter(Objects::nonNull).toList();
    }
  }

  /** The counters of one group. */
  private static final class Counts {

    final Map<Counter, Long> counters = new LinkedHashMap<>();
    /** How many counters in detail belong to a user or a /48. */
    private final Map<Counter, Integer> shares = new HashMap<>();

    void add(Counter counter) {
      counters.merge(placeFor(counter), 1L, Long::sum);
    }

    /** The common counter comes on top, but only if nothing else is left: it never takes a place. */
    private Counter placeFor(Counter counter) {
      if (counters.containsKey(counter)) {
        return counter;
      }
      boolean free = counters.size() < MAX_COUNTERS;
      var wider = counter.wider();
      if (free && wider.stream().allMatch(whole -> shares.getOrDefault(whole, 0) < MAX_SHARE)) {
        wider.forEach(whole -> shares.merge(whole, 1, Integer::sum));
        return counter;
      }
      return wider.stream().findFirst().filter(whole -> free || counters.containsKey(whole)).orElse(Counter.COMMON);
    }
  }

  private final Clock clock;
  private final ThrottledWarning failed = new ThrottledWarning(log, "A security event was not logged");
  private Map<Group, Counts> counts = new LinkedHashMap<>();

  /** User and session are null if they are not known without asking the database. */
  public void success(Event event, Long user, Long session, HttpServletRequest request) {
    guarded(() -> write(event, null, user, session, clientOf(request), 1));
  }

  /** User and session are null if they are not known without asking the database. */
  public void failure(Event event, Reason reason, Long user, Long session, HttpServletRequest request) {
    guarded(() -> write(event, reason, user, session, clientOf(request), 1));
  }

  /** For a failure that can come in large numbers: one line per minute for each client, with the number. */
  public void count(Event event, Reason reason, HttpServletRequest request) {
    count(event, reason, null, null, request);
  }

  /**
   * The same for each user, session and client; user and session are null if they are not known. Only with
   * ids from a token whose signature was checked or from the database, never from what the client wrote.
   */
  public void count(Event event, Reason reason, Long user, Long session, HttpServletRequest request) {
    guarded(() -> add(new Group(event, reason, user != null), new Counter(user, session, clientOf(request))));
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
    takeCounts().forEach((group, taken) -> taken.counters.forEach((counter, count) ->
        guarded(() -> write(group.event(), group.reason(), counter.user(), counter.session(), counter.client(), count))));
  }

  private synchronized void add(Group group, Counter counter) {
    counts.computeIfAbsent(group, _ -> new Counts()).add(counter);
  }

  private synchronized Map<Group, Counts> takeCounts() {
    var taken = counts;
    counts = new LinkedHashMap<>();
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
