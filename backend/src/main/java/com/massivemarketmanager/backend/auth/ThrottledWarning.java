package com.massivemarketmanager.backend.auth;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import org.slf4j.Logger;

/**
 * A warning whose frequency an outsider can drive (e.g. by sending requests) is written at most
 * once per interval, with the number of occurrences since the last line. Keeps the signal for
 * monitoring without letting anyone flood the log.
 */
public final class ThrottledWarning {

  private final Logger log;
  private final String message;
  private final Duration interval;
  private final Clock clock;
  private Instant lastLogged;
  private long suppressed;

  ThrottledWarning(Logger log, String message, Duration interval, Clock clock) {
    this.log = log;
    this.message = message;
    this.interval = interval;
    this.clock = clock;
  }

  public ThrottledWarning(Logger log, String message) {
    this(log, message, Duration.ofMinutes(1), Clock.systemUTC());
  }

  /** {@code detail} must not contain personal data or secrets. */
  public synchronized void occurred(String detail) {
    Instant now = clock.instant();
    if (lastLogged != null && now.isBefore(lastLogged.plus(interval))) {
      suppressed++;
      return;
    }
    log.warn("{} ({}; {} more since the last warning)", message, detail, suppressed);
    lastLogged = now;
    suppressed = 0;
  }
}
