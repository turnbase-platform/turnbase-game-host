package io.turnbase.gamehost.sandbox;

import static net.logstash.logback.argument.StructuredArguments.kv;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.turnbase.gamehost.runtime.CallLimits;
import io.turnbase.gamehost.runtime.ContextKey;
import io.turnbase.gamehost.runtime.GameBridge;
import io.turnbase.gamehost.runtime.GameCallFailedException;
import io.turnbase.gamehost.runtime.GameRuntime;
import io.turnbase.gamehost.runtime.GameRuntimeUnavailableException;
import io.turnbase.gamehost.sandbox.GameSandbox.Closed;
import io.turnbase.gamehost.wire.SandboxWire;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.function.LongSupplier;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * One sandbox per room. A sandbox is used for one room and destroyed with it; a room left idle
 * loses its sandbox and gets a new one, restored from the session record, on its next input.
 *
 * <p>There is no other way to run a game here: without the launcher nothing starts.
 */
public final class SandboxGameRuntime implements GameRuntime, AutoCloseable {

  private static final Logger log = LoggerFactory.getLogger(SandboxGameRuntime.class);

  /** A pooled sandbox may have died while it waited, which says nothing about the next one. */
  private static final int START_ATTEMPTS = 2;

  private final SandboxConnector connector;
  private final Duration startTimeout;
  private final CallLimits limits;
  private final Duration idleEviction;
  private final MeterRegistry meters;
  private final SandboxMonitor monitor;
  private final LongSupplier nanoTime;
  private final ScheduledExecutorService timer;
  private final Map<String, Entry> sandboxes = new ConcurrentHashMap<>();
  private final Map<String, ContextKey> sessions = new ConcurrentHashMap<>();

  private record Entry(GameSandbox sandbox, long lastUsedNanos) {}

  SandboxGameRuntime(
      SandboxConnector connector,
      SandboxMonitor.StatusSource launcherStatus,
      Duration startTimeout,
      CallLimits limits,
      Duration idleEviction,
      MeterRegistry meters,
      LongSupplier nanoTime) {
    this.connector = connector;
    this.startTimeout = startTimeout;
    this.limits = limits;
    this.idleEviction = idleEviction;
    this.meters = meters;
    this.monitor = new SandboxMonitor(launcherStatus, meters);
    this.nanoTime = nanoTime;
    ScheduledThreadPoolExecutor executor =
        new ScheduledThreadPoolExecutor(
            1, Thread.ofPlatform().name("sandbox-deadlines").daemon().factory());
    executor.setRemoveOnCancelPolicy(true);
    this.timer = executor;
    Gauge.builder("turnbase.sandbox.live", sandboxes, Map::size).register(meters);
    Gauge.builder("turnbase.sandbox.slow_calls", limits, CallLimits::slowCalls).register(meters);
    // From zero: Prometheus sees no increase in a counter that first appears at one, so the first
    // malformed reply after a start would raise no alert.
    for (Closed reason : Closed.values()) {
      closedCounter(reason);
    }
  }

  private Counter closedCounter(Closed reason) {
    return meters.counter("turnbase.sandbox.closed", "reason", reason.name());
  }

  @Override
  public GameBridge bridge(String sessionId, ContextKey key, Path artifact) {
    Entry entry =
        sandboxes.computeIfPresent(
            sessionId,
            (id, live) ->
                live.sandbox().isOpen() ? new Entry(live.sandbox(), nanoTime.getAsLong()) : null);
    if (entry != null) {
      return entry.sandbox();
    }
    GameSandbox sandbox = start(sessionId, key, artifact);
    sandboxes.put(sessionId, new Entry(sandbox, nanoTime.getAsLong()));
    return sandbox;
  }

  private GameSandbox start(String sessionId, ContextKey key, Path artifact) {
    byte[] jar = readJar(artifact);
    Timer.Sample sample = Timer.start(meters);
    RuntimeException last = null;
    for (int attempt = 0; attempt < START_ATTEMPTS; attempt++) {
      GameSandbox sandbox;
      try {
        sandbox =
            new GameSandbox(
                connector.open(),
                timer,
                limits,
                (closed, reason) -> closed(closed, sessionId, key, reason));
      } catch (IOException e) {
        throw new GameRuntimeUnavailableException("the sandbox launcher is not reachable", e);
      }
      try {
        sandbox.load(jar, startTimeout);
        monitor.joined(Objects.requireNonNull(sandbox.id()), sessionId, key);
        if (!sandbox.isOpen()) {
          monitor.closed(sandbox.id());
        }
        sample.stop(meters.timer("turnbase.sandbox.start"));
        return sandbox;
      } catch (GameCallFailedException e) {
        last = e;
      } catch (RuntimeException e) {
        sandbox.close();
        throw e;
      }
    }
    throw new GameRuntimeUnavailableException("no sandbox could be started", last);
  }

  private static byte[] readJar(Path artifact) {
    try {
      long size = Files.size(artifact);
      if (size > SandboxWire.MAX_JAR_BYTES) {
        throw new GameRuntimeUnavailableException(
            "the game jar has " + size + " bytes, the limit is " + SandboxWire.MAX_JAR_BYTES, null);
      }
      return Files.readAllBytes(artifact);
    } catch (IOException e) {
      throw new GameRuntimeUnavailableException("the game jar cannot be read", e);
    }
  }

  private void closed(GameSandbox sandbox, String sessionId, ContextKey key, Closed reason) {
    closedCounter(reason).increment();
    monitor.closed(sandbox.id());
    switch (reason) {
      case TIMEOUT, SLOW_LIMIT, CRASHED, MALFORMED_REPLY ->
          log.warn(
              "Sandbox destroyed {} {} {} {} {}",
              kv("reason", reason),
              kv("sandboxId", sandbox.id()),
              kv("sessionId", sessionId),
              kv("gameId", key.gameId()),
              kv("gameVersion", key.version()));
      case ROOM_ENDED, IDLE, HOST_STOPPED -> {}
    }
  }

  @Override
  public boolean holds(String sessionId) {
    Entry entry = sandboxes.get(sessionId);
    return entry != null && entry.sandbox().isOpen();
  }

  @Override
  public void sessionStarted(String sessionId, ContextKey key) {
    sessions.put(sessionId, key);
  }

  @Override
  public void sessionEnded(String sessionId, ContextKey key) {
    sessions.remove(sessionId);
  }

  @Override
  public void dispose(String sessionId, ContextKey key) {
    drop(sandboxes.remove(sessionId), Closed.ROOM_ENDED);
  }

  @Override
  public void abort(String sessionId) {
    drop(sandboxes.get(sessionId), Closed.ROOM_ENDED);
  }

  /** Asks the launcher how the sandboxes are doing. */
  void watch() {
    monitor.look();
  }

  /** Closes the sandboxes of rooms without input for {@code idleEviction}. */
  void evictIdle() {
    long now = nanoTime.getAsLong();
    for (String sessionId : Set.copyOf(sandboxes.keySet())) {
      sandboxes.computeIfPresent(
          sessionId,
          (id, entry) -> {
            boolean idle = now - entry.lastUsedNanos() >= idleEviction.toNanos();
            if (idle || !entry.sandbox().isOpen()) {
              drop(entry, Closed.IDLE);
              return null;
            }
            return entry;
          });
    }
  }

  private static void drop(@Nullable Entry entry, Closed reason) {
    if (entry != null) {
      entry.sandbox().close(reason);
    }
  }

  @Override
  public Optional<CallLimits> callLimits() {
    return Optional.of(limits);
  }

  @Override
  public Set<ContextKey> liveContextKeys() {
    return Set.copyOf(sessions.values());
  }

  @Override
  public int activeSessionCount() {
    return sessions.size();
  }

  @Override
  public void close() {
    for (Entry entry : sandboxes.values()) {
      entry.sandbox().close(Closed.HOST_STOPPED);
    }
    sandboxes.clear();
    timer.shutdownNow();
  }
}
