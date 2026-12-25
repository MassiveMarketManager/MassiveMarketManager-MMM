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
 *   <li>Client over all addresses: a budget of wrong passwords. Checked second, so a forgotten script
 *       with one wrong password cannot use up the budget of a whole office.</li>
 *   <li>A device that signed in to the account before is exempt from both, and from the limits of its
 *       network address (RequestLimitFilter); it has a limit of its own. Otherwise a neighbour
 *       behind the same address could lock the owner out (no lockout by others, decision D10).</li>
 * </ul>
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
   * @param last  time of the last attempt (System.nanoTime)
   * @param pause how long after it the next one is allowed, 0 = at once
   */
  private record State(int attempts, long last, long pause) {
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

  /** An attempt from a device the account knows; RequestLimitFilter has already counted it. */
  public Attempt startKnown(long accountId) {
    return new Attempt() {
      @Override
      public void succeeded(Long id) {
        // its own limit simply fills up again
      }

      @Override
      public void undo() {
        limiter.giveBackKnownDevice(accountId);
      }
    };
  }

  /** Clients and addresses remembered at the moment. */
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
    Duration pause = startPair(pair, unknownClient);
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
        throw new SignInRefusedException(wait, Reason.WRONG_PASSWORD_LIMIT);
      }
    }
    return new Attempt() {
      @Override
      public void succeeded(Long accountId) {
        pairs.invalidate(pair);
        if (!unknownClient && limiter.mayRefund(accountId)) {
          limiter.giveBack(client, Limit.FAILED_SIGN_IN);
        }
      }

      @Override
      public void undo() {
        undoPair(pair);
        if (!unknownClient) {
          limiter.giveBack(client, Limit.FAILED_SIGN_IN);
        }
      }
    };
  }

  private Duration startPair(String pair, boolean unknownClient) {
    long now = nanoTime.getAsLong();
    var wait = new AtomicReference<>(Duration.ZERO);
    State after = pairs.asMap().compute(pair, (_, old) -> {
      State state = old == null || now - old.last() >= props.forgetAfter().toNanos() ? new State(0, now, 0) : old;
      long left = state.pause() - (now - state.last());
      if (left > 0) {
        wait.set(Duration.ofNanos(left));
        return state; // asking during a pause does not make it longer
      }
      int attempts = state.attempts() + 1;
      return new State(attempts, now, attempts < props.freeAttempts() ? 0 : pause(attempts, unknownClient).toNanos());
    });
    if (wait.get().isZero() && after.pause() > 0) {
      paused.occurred("for " + Duration.ofNanos(after.pause()).toMinutes() + " min");
    }
    return wait.get();
  }

  private Duration pause(int attempts, boolean unknownClient) {
    int step = Math.min(attempts - props.freeAttempts(), props.pauses().size() - 1);
    Duration pause = props.pauses().get(step);
    return unknownClient && pause.compareTo(LONGEST_PAUSE_OF_UNKNOWN_CLIENTS) > 0 ? LONGEST_PAUSE_OF_UNKNOWN_CLIENTS : pause;
  }

  private void undoPair(String pair) {
    pairs.asMap().computeIfPresent(pair, (_, state) ->
        state.attempts() <= 1 ? null : new State(state.attempts() - 1, state.last(), 0));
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
