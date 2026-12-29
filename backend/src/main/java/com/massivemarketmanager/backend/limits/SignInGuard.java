package com.massivemarketmanager.backend.limits;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.RemovalCause;
import com.massivemarketmanager.backend.auth.ThrottledWarning;
import com.massivemarketmanager.backend.security.SecurityLog.Reason;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.HexFormat;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Decides whether a password may be checked at all.
 *
 * <p>Every attempt is counted before the check and given back after a success or if nothing was
 * checked. Counted afterwards, a hundred parallel requests would all get through.
 *
 * <ul>
 *   <li>Client and address together: some free attempts, then growing pauses, up to a day.</li>
 *   <li>The same for a whole IPv6 network (/48) and the address, with four times the free attempts: one
 *       customer can have 65,536 clients. Accepted trade-off: others in the network can keep a new device of
 *       the owner waiting, like others behind the same IPv4 address.</li>
 *   <li>Client over all addresses: a budget of wrong passwords. Checked last, so a forgotten script
 *       with one wrong password cannot use up the budget of a whole office.</li>
 *   <li>A device that signed in to the account before is exempt from all of these, and from the limits of
 *       its network address (RequestLimitFilter); it has limits of its own. Otherwise a neighbour
 *       behind the same address could lock the owner out (no lockout by others, decision D10). After too
 *       many wrong passwords with its cookie it counts like any other client: whoever uses the browser
 *       could otherwise go on guessing without pauses for as long as the cookie lives.</li>
 * </ul>
 * What one of them refuses does not count in the others.
 * E-mail addresses without an account are counted exactly like those with one. No address is stored: the
 * keys are HMACs with a random key that exists only in memory.
 *
 * <p>Requests without a public client address ({@link ClientAddress#UNKNOWN}) are all one client. On
 * purpose they have no budget of wrong passwords and pauses of at most a minute: anyone could use
 * them up and lock everybody out. The sign-in limit (ten times the ordinary one) still bounds the
 * password hashing, and a warning is logged, because this means that the proxy is set up wrongly.
 */
@Slf4j
@Component
public class SignInGuard {

  static final int MAX_PAIRS = 50_000;
  private static final Duration LONGEST_PAUSE_OF_UNKNOWN_CLIENTS = Duration.ofMinutes(1);

  private final Limiter limiter;
  private final LimitProps props;
  private final LongSupplier nanoTime;
  private final Cache<String, State> pairs;
  private final SecretKeySpec key;

  private final ThrottledWarning paused = new ThrottledWarning(log, "Sign-in paused after repeated wrong passwords");

  /**
   * @param last       time of the last attempt (System.nanoTime)
   * @param pause      how long after it the next one is allowed, 0 = at once
   * @param attempt    the last attempt, null once it was given back; only {@link #undoInNetwork} needs this
   * @param beforeLast time of the attempt before it, for the same reason
   */
  private record State(int attempts, long last, long pause, Object attempt, long beforeLast) {
  }

  @Autowired
  public SignInGuard(Limiter limiter, LimitProps props) {
    this(limiter, props, System::nanoTime);
  }

  SignInGuard(Limiter limiter, LimitProps props, LongSupplier nanoTime) {
    this.limiter = limiter;
    this.props = props;
    this.nanoTime = nanoTime;
    pairs = Caffeine.newBuilder().maximumSize(MAX_PAIRS).expireAfterAccess(props.forgetAfter())
        .evictionListener((String _, State _, RemovalCause cause) -> limiter.warnIfFull(cause, "pauses")).build();
    byte[] random = new byte[32];
    new SecureRandom().nextBytes(random);
    key = new SecretKeySpec(random, "HmacSHA256");
  }

  /** An allowed attempt; exactly one of its methods is called, or none if the password was wrong. */
  public interface Attempt {
    /** The password was right. */
    void succeeded(Long accountId);

    /** No password was checked (server busy). */
    void undo();
  }

  /**
   * An attempt from a device the account knows; RequestLimitFilter has already counted the sign-in for the
   * cookie and the account. Here it counts as a possible wrong password of the cookie. If parallel requests
   * have just used those up, it is an ordinary attempt: the client pays, and the other two get theirs back.
   */
  public Attempt startKnown(KnownDevices.Device device, String client, String email) {
    if (!limiter.tryTakeDevice(device)) {
      limiter.giveBackDeviceSignIn(device);
      return start(client, email, false);
    }
    return new Attempt() {
      @Override
      public void succeeded(Long id) {
        limiter.giveBackDevice(device); // the limits of the cookie and the account simply fill up again
      }

      @Override
      public void undo() {
        limiter.giveBackDevice(device);
        limiter.giveBackDeviceSignIn(device);
      }
    };
  }

  /** Clients and networks, each with an address, remembered at the moment. */
  long rememberedPairs() {
    return pairs.estimatedSize();
  }

  /**
   * Counts an attempt or throws {@link TooManyAttemptsException}; a {@link SignInRefusedException} if wrong
   * passwords are the cause and not an ordinary limit. Needs no database.
   *
   * @param paidByClient false if a device cookie has paid for the request, but turned out not to be for
   *     this account: then it counts for the client now. Otherwise the cookie of an attacker's own
   *     account would pay for attempts on others.
   */
  public Attempt start(String client, String email, boolean paidByClient) {
    if (!paidByClient) {
      limiter.take(client, Limit.ALL_REQUESTS);
      limiter.take(client, Limit.SIGN_IN);
    }
    boolean unknownClient = client.equals(ClientAddress.UNKNOWN);
    String pair = pairKey(client, email);
    String network = ClientAddress.networkOf(client);
    String networkPair = network == null ? null : pairKey(network, email);
    var attempt = new Object();
    Duration pause = startPair(pair, attempt, props.freeAttempts(), unknownClient);
    if (pause.isZero() && networkPair != null) {
      pause = startPair(networkPair, attempt, freeAttemptsOfNetwork(), false);
      if (!pause.isZero()) {
        undoPair(pair);
      }
    }
    if (!pause.isZero()) {
      // Costs nothing here, so it must not cost the others behind this address anything either: a
      // forgotten script would otherwise use up the sign-ins of a whole office.
      limiter.giveBack(client, Limit.SIGN_IN);
      throw new SignInRefusedException(pause, Reason.SIGN_IN_PAUSED);
    }
    if (!unknownClient) {
      Duration wait = limiter.tryTake(client, Limit.FAILED_SIGN_IN);
      if (!wait.isZero()) {
        undoPair(pair);
        undoInNetwork(networkPair, attempt);
        throw new SignInRefusedException(wait, Reason.WRONG_PASSWORD_LIMIT);
      }
    }
    return new Attempt() {
      @Override
      public void succeeded(Long accountId) {
        pairs.invalidate(pair);
        // Not reset: the owner's sign-in says nothing about the wrong passwords of the others.
        undoInNetwork(networkPair, attempt);
        if (!unknownClient && limiter.mayRefund(accountId)) {
          limiter.giveBack(client, Limit.FAILED_SIGN_IN);
        }
      }

      @Override
      public void undo() {
        undoPair(pair);
        undoInNetwork(networkPair, attempt);
        if (!unknownClient) {
          limiter.giveBack(client, Limit.FAILED_SIGN_IN);
        }
      }
    };
  }

  private int freeAttemptsOfNetwork() {
    return 4 * props.freeAttempts(); // the factor of a network everywhere, see ClientAddress
  }

  private Duration startPair(String pair, Object attempt, int freeAttempts, boolean unknownClient) {
    long now = nanoTime.getAsLong();
    var wait = new AtomicReference<>(Duration.ZERO);
    State after = pairs.asMap().compute(pair, (_, old) -> {
      State state = old == null || now - old.last() >= props.forgetAfter().toNanos()
          ? new State(0, now, 0, null, now) : old;
      long left = state.pause() - (now - state.last());
      if (left > 0) {
        wait.set(Duration.ofNanos(left));
        return state; // asking during a pause does not make it longer
      }
      int attempts = state.attempts() + 1;
      return new State(attempts, now, pause(attempts, freeAttempts, unknownClient).toNanos(), attempt, state.last());
    });
    if (wait.get().isZero() && after.pause() > 0) {
      paused.occurred("for " + Duration.ofNanos(after.pause()).toMinutes() + " min");
    }
    return wait.get();
  }

  private Duration pause(int attempts, int freeAttempts, boolean unknownClient) {
    if (attempts < freeAttempts) {
      return Duration.ZERO;
    }
    int step = Math.min(attempts - freeAttempts, props.pauses().size() - 1);
    Duration pause = props.pauses().get(step);
    return unknownClient && pause.compareTo(LONGEST_PAUSE_OF_UNKNOWN_CLIENTS) > 0 ? LONGEST_PAUSE_OF_UNKNOWN_CLIENTS : pause;
  }

  private void undoPair(String pair) {
    pairs.asMap().computeIfPresent(pair, (_, state) ->
        state.attempts() <= 1 ? null : new State(state.attempts() - 1, state.last(), 0, null, state.last()));
  }

  /**
   * As if this attempt had never been made. Many clients count here at once, so unlike undoPair it ends only
   * the attempt's own pause, not one that somebody else's attempt has started meanwhile. That one becomes as
   * long as it would have been without this attempt. Nor does it delay {@code forgetAfter}: otherwise the
   * wrong passwords of a network from which the owner signs in every day would add up for ever.
   *
   * @param networkPair null if the client is in no IPv6 network
   */
  private void undoInNetwork(String networkPair, Object attempt) {
    if (networkPair == null) {
      return;
    }
    pairs.asMap().computeIfPresent(networkPair, (_, state) -> {
      int attempts = state.attempts() - 1;
      if (attempts <= 0) {
        return null;
      }
      if (state.attempt() == attempt) { // the pause before it was over, or it would not have started
        return new State(attempts, state.beforeLast(), 0, null, state.beforeLast());
      }
      long pause = state.pause() == 0 ? 0 : pause(attempts, freeAttemptsOfNetwork(), false).toNanos();
      return new State(attempts, state.last(), pause, state.attempt(), state.beforeLast());
    });
  }

  private String pairKey(String client, String email) {
    try {
      Mac mac = Mac.getInstance("HmacSHA256");
      mac.init(key);
      return HexFormat.of().formatHex(mac.doFinal((client + '\n' + email).getBytes(StandardCharsets.UTF_8)));
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException(e);
    }
  }
}
