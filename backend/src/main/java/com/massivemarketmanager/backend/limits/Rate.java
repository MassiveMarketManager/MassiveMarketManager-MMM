package com.massivemarketmanager.backend.limits;

import java.time.Duration;

/**
 * A token bucket: {@code burst} requests are available at once, then {@code refill} more come back,
 * evenly spread, in every {@code per}.
 */
public record Rate(int burst, int refill, Duration per) {
  public Rate {
    if (burst < 1 || refill < 1 || per == null || !per.isPositive()) {
      throw new IllegalArgumentException("a limit needs burst >= 1, refill >= 1 and a positive period");
    }
  }

  Rate times(int factor) {
    return new Rate(burst * factor, refill * factor, per);
  }
}
