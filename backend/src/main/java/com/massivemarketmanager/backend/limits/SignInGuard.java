package com.massivemarketmanager.backend.limits;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.concurrent.atomic.AtomicReference;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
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
 *   <li>A device that signed in to the account before is exempt from both and has a limit of its own.
 *       Otherwise a neighbour behind the same address could lock the owner out (no lockout by others,
 *       decision D10).</li>
 * </ul>
 * Unknown addresses are counted exactly like known ones. No address is stored: the keys are HMACs
 * with a random key that exists only in memory.
 */
@Component
public class SignInGuard {

  static final int MAX_PAIRS = 50_000;
  private static final Duration LONGEST_PAUSE_OF_UNKNOWN_CLIENTS = Duration.ofMinutes(1);

  private final Limiter limiter;
  private final LimitProps props;
  private final Clock clock;
  private final Cache<String, State> pairs;
  private final SecretKeySpec key;

  /** @param next earliest time of the next attempt, null if there is no pause */
  private record State(int attempts, Instant next, Instant last) {
  }

  public SignInGuard(Limiter limiter, LimitProps props, Clock clock) {
    this.limiter = limiter;
    this.props = props;
    this.clock = clock;
    pairs = Caffeine.newBuilder().maximumSize(MAX_PAIRS).expireAfterAccess(props.forgetAfter()).build();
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
   * Counts an attempt or throws {@link TooManyAttemptsException}.
   *
   * @param knownTo id of the account if the device has proved that it signed in to it before, else null
   */
  public Attempt start(String client, String email, Long knownTo) {
    if (knownTo != null) {
      refuseAfter(limiter.tryTakeKnownDevice(knownTo));
      return new Attempt() {
        @Override
        public void succeeded(Long accountId) {
          // its own limit simply fills up again
        }

        @Override
        public void undo() {
          limiter.giveBackKnownDevice(knownTo);
        }
      };
    }

    boolean unknownClient = client.equals(ClientAddress.UNKNOWN);
    String pair = pairKey(client, email);
    refuseAfter(startPair(pair, unknownClient));
    if (!unknownClient) {
      Duration wait = limiter.tryTake(client, Limit.FAILED_SIGN_IN);
      if (!wait.isZero()) {
        undoPair(pair);
        throw new TooManyAttemptsException(wait);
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

  private static void refuseAfter(Duration wait) {
    if (!wait.isZero()) {
      throw new TooManyAttemptsException(wait);
    }
  }

  private Duration startPair(String pair, boolean unknownClient) {
    Instant now = clock.instant();
    var wait = new AtomicReference<>(Duration.ZERO);
    pairs.asMap().compute(pair, (_, old) -> {
      State state = old == null || !old.last().plus(props.forgetAfter()).isAfter(now) ? new State(0, null, now) : old;
      if (state.next() != null && state.next().isAfter(now)) {
        wait.set(Duration.between(now, state.next()));
        return state; // asking during a pause does not make it longer
      }
      int attempts = state.attempts() + 1;
      return new State(attempts, attempts < props.freeAttempts() ? null : now.plus(pause(attempts, unknownClient)), now);
    });
    return wait.get();
  }

  private Duration pause(int attempts, boolean unknownClient) {
    int step = Math.min(attempts - props.freeAttempts(), props.pauses().size() - 1);
    Duration pause = props.pauses().get(step);
    return unknownClient && pause.compareTo(LONGEST_PAUSE_OF_UNKNOWN_CLIENTS) > 0 ? LONGEST_PAUSE_OF_UNKNOWN_CLIENTS : pause;
  }

  private void undoPair(String pair) {
    pairs.asMap().computeIfPresent(pair, (_, state) ->
        state.attempts() <= 1 ? null : new State(state.attempts() - 1, null, state.last()));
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
