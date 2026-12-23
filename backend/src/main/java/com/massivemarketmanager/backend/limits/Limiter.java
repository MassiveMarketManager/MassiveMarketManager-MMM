package com.massivemarketmanager.backend.limits;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.RemovalCause;
import com.massivemarketmanager.backend.auth.ThrottledWarning;
import io.github.bucket4j.Bandwidth;
import io.github.bucket4j.Bucket;
import io.github.bucket4j.TimeMeter;
import java.time.Clock;
import java.time.Duration;
import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * Counts per client, per account and overall, in memory: there is one instance, and a restart may
 * forget. The number of remembered clients is bounded, or an attacker with many addresses could use
 * up the memory.
 */
@Slf4j
@Component
public class Limiter {

  static final int MAX_ENTRIES = 20_000;
  /** Longer than any bucket takes to fill up again, so forgetting an idle entry changes nothing. */
  private static final Duration IDLE = Duration.ofHours(25);
  private static final int UNKNOWN_FACTOR = 10;

  private final LimitProps props;
  private final TimeMeter time;
  private final Cache<String, Map<Limit, Bucket>> clients;
  private final Cache<Long, Account> accounts;
  private final Bucket signUps;

  private final ThrottledWarning reached = new ThrottledWarning(log, "A request limit was reached");
  private final ThrottledWarning full = new ThrottledWarning(log, "Limits forgot active clients: too many at once");
  private final ThrottledWarning unknown =
      new ThrottledWarning(log, "Requests without a public client address: is the reverse proxy sending it?");
  private final ThrottledWarning closed = new ThrottledWarning(log, "Sign-up is closed: the overall limit is used up");

  private record Account(Bucket refunds, Bucket knownDevice) {
  }

  public Limiter(LimitProps props, Clock clock) {
    this.props = props;
    this.time = new TimeMeter() {
      @Override
      public long currentTimeNanos() {
        return TimeUnit.MILLISECONDS.toNanos(clock.millis());
      }

      @Override
      public boolean isWallClockBased() {
        return true;
      }
    };
    clients = Caffeine.newBuilder().maximumSize(MAX_ENTRIES).expireAfterAccess(IDLE)
        .evictionListener((String client, Map<Limit, Bucket> buckets, RemovalCause cause) -> {
          if (cause == RemovalCause.SIZE) {
            full.occurred("more than " + MAX_ENTRIES);
          }
        }).build();
    accounts = Caffeine.newBuilder().maximumSize(MAX_ENTRIES).expireAfterAccess(IDLE).build();
    signUps = bucket(props.allSignUps());
  }

  /** Clients remembered at the moment. */
  long rememberedClients() {
    return clients.estimatedSize();
  }

  /** Counts one request; throws if the client has none left. */
  public void take(String client, Limit limit) {
    Duration wait = tryTake(client, limit);
    if (!wait.isZero()) {
      throw new TooManyAttemptsException(wait);
    }
  }

  /** Counts one request and returns zero, or counts nothing and returns the time to wait. */
  Duration tryTake(String client, Limit limit) {
    if (client.equals(ClientAddress.UNKNOWN)) {
      unknown.occurred("ten times the limits for all of them together");
    }
    return tryTake(bucketOf(client, limit), limit.name());
  }

  void giveBack(String client, Limit limit) {
    bucketOf(client, limit).addTokens(1); // never more than the burst
  }

  /** Sign-in from a device the account knows. */
  Duration tryTakeKnownDevice(Long accountId) {
    return tryTake(account(accountId).knownDevice(), "KNOWN_DEVICE");
  }

  void giveBackKnownDevice(Long accountId) {
    account(accountId).knownDevice().addTokens(1);
  }

  boolean mayRefund(Long accountId) {
    return account(accountId).refunds().tryConsume(1);
  }

  /**
   * Counts one sign-up of anyone. To be called for every accepted request, before anything depends
   * on the address: if only new addresses counted, the limit would tell which ones exist.
   */
  public Duration tryTakeSignUp() {
    var probe = signUps.tryConsumeAndReturnRemaining(1);
    if (probe.isConsumed()) {
      return Duration.ZERO;
    }
    closed.occurred("mail quota");
    return Duration.ofNanos(probe.getNanosToWaitForRefill());
  }

  private Duration tryTake(Bucket bucket, String name) {
    var probe = bucket.tryConsumeAndReturnRemaining(1);
    if (probe.isConsumed()) {
      return Duration.ZERO;
    }
    reached.occurred(name);
    return Duration.ofNanos(probe.getNanosToWaitForRefill());
  }

  private Bucket bucketOf(String client, Limit limit) {
    Map<Limit, Bucket> buckets = clients.get(client, _ -> new EnumMap<>(Limit.class));
    synchronized (buckets) {
      return buckets.computeIfAbsent(limit, l -> {
        Rate rate = l.rate(props);
        return bucket(client.equals(ClientAddress.UNKNOWN) ? rate.times(UNKNOWN_FACTOR) : rate);
      });
    }
  }

  private Account account(Long id) {
    return accounts.get(id, _ -> new Account(bucket(props.refund()), bucket(props.knownDevice())));
  }

  private Bucket bucket(Rate rate) {
    return Bucket.builder()
        .addLimit(Bandwidth.builder().capacity(rate.burst()).refillGreedy(rate.refill(), rate.per()).build())
        .withCustomTimePrecision(time)
        .build();
  }
}
