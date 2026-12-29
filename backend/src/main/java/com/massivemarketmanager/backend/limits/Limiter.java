package com.massivemarketmanager.backend.limits;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.RemovalCause;
import com.massivemarketmanager.backend.auth.ThrottledWarning;
import io.github.bucket4j.Bandwidth;
import io.github.bucket4j.Bucket;
import io.github.bucket4j.TimeMeter;
import java.time.Duration;
import java.util.EnumMap;
import java.util.Map;
import java.util.function.LongSupplier;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Counts per client, account, session and device cookie and overall, in memory: there is one instance, and
 * a restart may forget. The number of remembered clients is bounded, or an attacker with many addresses could use
 * up the memory.
 */
@Slf4j
@Component
public class Limiter {

  static final int MAX_ENTRIES = 20_000;
  /** Longer than any bucket takes to fill up again, so forgetting an idle entry changes nothing. */
  private static final Duration IDLE = Duration.ofHours(25);
  /** More than the others, because these are kept for months: one for every cookie with a wrong password. */
  static final int MAX_DEVICES = 50_000;

  private final LimitProps props;
  private final TimeMeter time;
  private final Cache<String, Map<Limit, Bucket>> clients;
  private final Cache<Long, Account> accounts;
  private final Cache<Long, Bucket> sessions;
  private final Cache<String, Bucket> deviceSignIns;
  private final Cache<String, Integer> devices;
  private final Bucket signUps;

  private final ThrottledWarning reached = new ThrottledWarning(log, "A request limit was reached");
  private final ThrottledWarning full = new ThrottledWarning(log, "Limits forgot active clients: too many at once");
  private final ThrottledWarning unknown =
      new ThrottledWarning(log, "Requests without a public client address: is the reverse proxy sending it?");
  private final ThrottledWarning closed = new ThrottledWarning(log, "Sign-up is closed: the overall limit is used up");

  private record Account(Bucket refunds, Bucket signIns, Bucket requests, Bucket refreshes) {
  }

  @Autowired
  public Limiter(LimitProps props) {
    this(props, System::nanoTime);
  }

  /** @param nanoTime must never go back: with the time of day, a corrected clock would freeze all limits */
  Limiter(LimitProps props, LongSupplier nanoTime) {
    this.props = props;
    this.time = new TimeMeter() {
      @Override
      public long currentTimeNanos() {
        return nanoTime.getAsLong();
      }

      @Override
      public boolean isWallClockBased() {
        return false;
      }
    };
    clients = Caffeine.newBuilder().maximumSize(MAX_ENTRIES).expireAfterAccess(IDLE)
        .evictionListener((String _, Map<Limit, Bucket> _, RemovalCause cause) -> warnIfFull(cause, "clients")).build();
    accounts = Caffeine.newBuilder().maximumSize(MAX_ENTRIES).expireAfterAccess(IDLE)
        .evictionListener((Long _, Account _, RemovalCause cause) -> warnIfFull(cause, "accounts")).build();
    sessions = Caffeine.newBuilder().maximumSize(MAX_ENTRIES).expireAfterAccess(IDLE)
        .evictionListener((Long _, Bucket _, RemovalCause cause) -> warnIfFull(cause, "sessions")).build();
    deviceSignIns = Caffeine.newBuilder().maximumSize(MAX_ENTRIES).expireAfterAccess(IDLE)
        .evictionListener((String _, Bucket _, RemovalCause cause) -> warnIfFull(cause, "sign-ins of devices")).build();
    // Not IDLE: this count does not fill up again. As long as a cookie can live: forgotten earlier, it would
    // get its attempts again.
    devices = Caffeine.newBuilder().maximumSize(MAX_DEVICES).expireAfterWrite(KnownDevices.LIFETIME).ticker(nanoTime::getAsLong)
        .evictionListener((String _, Integer _, RemovalCause cause) -> warnIfFull(cause, "device cookies")).build();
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

  /** Forgetting because of the size resets counters: somebody uses very many addresses. */
  void warnIfFull(RemovalCause cause, String what) {
    if (cause == RemovalCause.SIZE) {
      full.occurred(what);
    }
  }

  long rememberedAccounts() {
    return accounts.estimatedSize();
  }

  long rememberedSessions() {
    return sessions.estimatedSize();
  }

  /** Counts one request and returns zero, or counts nothing and returns the time to wait. */
  Duration tryTake(String client, Limit limit) {
    if (client.equals(ClientAddress.UNKNOWN)) {
      unknown.occurred("ten times the limits for all of them together");
    }
    String network = ClientAddress.networkOf(client);
    if (network != null) { // first, so one network cannot create any number of clients
      Duration wait = tryTake(bucketOf(network, limit), limit.name());
      if (!wait.isZero()) {
        return wait;
      }
    }
    Duration wait = tryTake(bucketOf(client, limit), limit.name());
    if (network != null && !wait.isZero()) {
      bucketOf(network, limit).addTokens(1);
    }
    return wait;
  }

  void giveBack(String client, Limit limit) {
    bucketOf(client, limit).addTokens(1); // never more than the burst
    String network = ClientAddress.networkOf(client);
    if (network != null) {
      bucketOf(network, limit).addTokens(1);
    }
  }

  /**
   * A sign-in with a genuine device cookie: counts for the cookie and for all cookies of the account
   * together, or for neither. Only for genuine ones; anything else could fill the memory.
   */
  Duration tryTakeDeviceSignIn(KnownDevices.Device device) {
    Duration wait = tryTake(signInsOf(device), "DEVICE_SIGN_IN");
    if (!wait.isZero()) {
      return wait;
    }
    wait = tryTake(account(device.accountId()).signIns(), "ACCOUNT_SIGN_IN");
    if (!wait.isZero()) {
      signInsOf(device).addTokens(1);
    }
    return wait;
  }

  void giveBackDeviceSignIn(KnownDevices.Device device) {
    signInsOf(device).addTokens(1);
    account(device.accountId()).signIns().addTokens(1);
  }

  private Bucket signInsOf(KnownDevices.Device device) {
    return deviceSignIns.get(device.id(), _ -> bucket(props.deviceSignIn()));
  }

  long rememberedDeviceSignIns() {
    return deviceSignIns.estimatedSize();
  }

  /**
   * Counts a password tried with this cookie, or returns false: it has had its wrong passwords and exempts
   * from nothing any more. Per cookie, so the other devices of the account keep their exemption.
   */
  boolean tryTakeDevice(KnownDevices.Device device) {
    if (devices.asMap().merge(device.id(), 1, Integer::sum) <= props.deviceAttempts()) {
      return true;
    }
    giveBackDevice(device);
    return false;
  }

  void giveBackDevice(KnownDevices.Device device) {
    devices.asMap().computeIfPresent(device.id(), (_, attempts) -> attempts <= 1 ? null : attempts - 1);
  }

  /** Counts nothing. */
  boolean isUsedUp(KnownDevices.Device device) {
    Integer attempts = devices.getIfPresent(device.id());
    return attempts != null && attempts >= props.deviceAttempts();
  }

  long rememberedDevices() {
    return devices.estimatedSize();
  }

  /** Any request with a valid access token: all tokens of the account, from every address, together. */
  Duration tryTakeAccount(Long accountId) {
    return tryTake(account(accountId).requests(), "ACCOUNT_REQUESTS");
  }

  /**
   * A refresh or sign-out: counts for the session and for all sessions of the account together, or for
   * neither. Only for ids from a genuine cookie; anything else could fill the memory.
   */
  Duration tryTakeSession(long sessionId, long accountId) {
    Bucket session = sessions.get(sessionId, _ -> bucket(props.sessionRefresh()));
    Duration wait = tryTake(session, "SESSION_REFRESH");
    if (!wait.isZero()) {
      return wait;
    }
    wait = tryTake(account(accountId).refreshes(), "ACCOUNT_REFRESH");
    if (!wait.isZero()) {
      session.addTokens(1);
    }
    return wait;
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
        return bucket(rate.times(ClientAddress.factorOf(client)));
      });
    }
  }

  private Account account(Long id) {
    return accounts.get(id, _ -> new Account(bucket(props.refund()), bucket(props.accountSignIn()),
        bucket(props.accountRequests()), bucket(props.accountRefresh())));
  }

  private Bucket bucket(Rate rate) {
    return Bucket.builder()
        .addLimit(Bandwidth.builder().capacity(rate.burst()).refillGreedy(rate.refill(), rate.per()).build())
        .withCustomTimePrecision(time)
        .build();
  }
}
