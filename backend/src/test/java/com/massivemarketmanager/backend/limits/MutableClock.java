package com.massivemarketmanager.backend.limits;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

/** A clock the test moves. */
public class MutableClock extends Clock {

  private volatile Instant now = Instant.parse("2027-01-01T00:00:00Z");

  public void advance(Duration by) {
    now = now.plus(by);
  }

  /** The same time as System.nanoTime would give it. */
  long nanos() {
    return java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(now.toEpochMilli());
  }

  @Override
  public Instant instant() {
    return now;
  }

  @Override
  public ZoneId getZone() {
    return ZoneOffset.UTC;
  }

  @Override
  public Clock withZone(ZoneId zone) {
    return this;
  }
}
