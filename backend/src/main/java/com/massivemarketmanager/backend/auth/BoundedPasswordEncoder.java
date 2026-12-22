package com.massivemarketmanager.backend.auth;

import java.time.Duration;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.crypto.password.PasswordEncoder;

/**
 * Normalises passwords ({@link Passwords#normalize}) and limits how many are hashed at once.
 *
 * <p>Argon2id is meant to be expensive: every hash takes about 19 MiB of memory and a CPU core for
 * tens of milliseconds, and sign-in is open to everyone. Measured with 2 cores and 1 GB: without
 * a limit, 200 simultaneous sign-ins stop the whole API from answering; with it, the rest of the
 * API keeps working.
 *
 * <p>Two limits: hashes running at the same time (more than there are CPU cores lowers the number
 * done per second), and requests waiting for a slot (otherwise the waiting ones would occupy every request
 * thread and stop the rest of the API too). Whoever gets no slot in time gets a
 * {@link PasswordHashingBusyException}, whatever the address or password.
 */
@Slf4j
public final class BoundedPasswordEncoder implements PasswordEncoder {

  private final PasswordEncoder delegate;
  private final Semaphore slots;
  private final int maxWaiting;
  private final Duration maxWait;
  private final AtomicInteger waiting = new AtomicInteger();
  private final ThrottledWarning busy = new ThrottledWarning(log, "Password hashing at its limit; answered 503");

  public BoundedPasswordEncoder(PasswordEncoder delegate, int maxParallel, int maxWaiting, Duration maxWait) {
    this.delegate = delegate;
    this.slots = new Semaphore(maxParallel, true);
    this.maxWaiting = maxWaiting;
    this.maxWait = maxWait;
  }

  @Override
  public String encode(CharSequence rawPassword) {
    String password = Passwords.normalize(rawPassword);
    return withSlot(() -> delegate.encode(password));
  }

  @Override
  public boolean matches(CharSequence rawPassword, String encodedPassword) {
    String password = Passwords.normalize(rawPassword);
    return withSlot(() -> delegate.matches(password, encodedPassword));
  }

  /** Only reads the parameters stored in the hash: needs no slot. */
  @Override
  public boolean upgradeEncoding(String encodedPassword) {
    return delegate.upgradeEncoding(encodedPassword);
  }

  /** Requests currently waiting for a slot. */
  int waiting() {
    return waiting.get();
  }

  private <T> T withSlot(Supplier<T> hashing) {
    acquireSlot();
    try {
      return hashing.get();
    } finally {
      slots.release();
    }
  }

  private void acquireSlot() {
    try {
      if (slots.tryAcquire(0, TimeUnit.SECONDS)) { // unlike tryAcquire(), does not overtake waiters
        return;
      }
      if (waiting.incrementAndGet() > maxWaiting) {
        waiting.decrementAndGet();
        throw busy("queue full");
      }
      try {
        if (!slots.tryAcquire(maxWait.toMillis(), TimeUnit.MILLISECONDS)) {
          throw busy("waited too long");
        }
      } finally {
        waiting.decrementAndGet();
      }
    } catch (InterruptedException _) {
      Thread.currentThread().interrupt();
      throw busy("interrupted");
    }
  }

  private PasswordHashingBusyException busy(String reason) {
    busy.occurred(reason);
    return new PasswordHashingBusyException();
  }
}
