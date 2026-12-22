package io.turnbase.gamehost.runtime;

import java.time.Duration;
import java.util.concurrent.Semaphore;

/**
 * How long a game call may take, and how many may be slow at one time. Every call holds a thread of
 * this host until it ends, and games are untrusted, so a call that is not over after {@code
 * slowAfter} needs one of {@code maxSlowCalls} places to go on. If none is free it ends there. A
 * call that answers quickly never needs a place, so slow games cannot take anything from it.
 */
public final class CallLimits {

  private final Duration timeout;
  private final Duration slowAfter;
  private final int maxSlowCalls;
  private final Semaphore places;

  public CallLimits(Duration timeout, Duration slowAfter, int maxSlowCalls) {
    if (maxSlowCalls < 1) {
      throw new IllegalArgumentException("maxSlowCalls must be at least 1, got: " + maxSlowCalls);
    }
    this.timeout = timeout;
    this.slowAfter = slowAfter;
    this.maxSlowCalls = maxSlowCalls;
    this.places = new Semaphore(maxSlowCalls);
  }

  public Duration timeout() {
    return timeout;
  }

  public Duration slowAfter() {
    return slowAfter;
  }

  /** Slow calls in progress now. */
  public int slowCalls() {
    return maxSlowCalls - places.availablePermits();
  }

  public Call begin() {
    return new Call();
  }

  /** One call in progress. Closing it gives back the place it may have taken. */
  public final class Call implements AutoCloseable {
    private boolean over;
    private boolean holdsPlace;

    private Call() {}

    /** Asked once {@link #slowAfter} has passed; {@code false} means the call must end now. */
    public synchronized boolean mayGoOn() {
      if (!over && !holdsPlace) {
        holdsPlace = places.tryAcquire();
        return holdsPlace;
      }
      return true;
    }

    @Override
    public synchronized void close() {
      over = true;
      if (holdsPlace) {
        holdsPlace = false;
        places.release();
      }
    }
  }
}
