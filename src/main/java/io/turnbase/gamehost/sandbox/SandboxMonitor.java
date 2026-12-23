package io.turnbase.gamehost.sandbox;

import static net.logstash.logback.argument.StructuredArguments.kv;

import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import io.turnbase.gamehost.launcher.LauncherStatus;
import io.turnbase.gamehost.launcher.LauncherStatus.Died;
import io.turnbase.gamehost.launcher.LauncherStatus.Live;
import io.turnbase.gamehost.runtime.ContextKey;
import java.io.IOException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Makes metrics of what the launcher sees. The launcher knows what a sandbox uses and how it died,
 * but not which game is in it; this side knows the game. Nothing here comes from inside a sandbox.
 */
final class SandboxMonitor {

  private static final Logger log = LoggerFactory.getLogger(SandboxMonitor.class);

  /** The game of a sandbox that waits for a room, or that a former Game Host left behind. */
  private static final ContextKey NO_GAME = new ContextKey("none", "none");

  /** How the launcher is asked for its status. */
  @FunctionalInterface
  interface StatusSource {
    LauncherStatus read() throws IOException;
  }

  private static final class Room {
    private final String sessionId;
    private final ContextKey key;
    private volatile boolean closed;

    private Room(String sessionId, ContextKey key) {
      this.sessionId = sessionId;
      this.key = key;
    }
  }

  private static final class Usage {
    private final ContextKey key;
    private final List<Meter> meters;
    private volatile Live latest;

    private Usage(Live first, ContextKey key, MeterRegistry registry) {
      this.latest = first;
      this.key = key;
      Tags tags = game(key).and("sandbox", first.id());
      this.meters =
          List.of(
              Gauge.builder("turnbase.sandbox.memory", this, usage -> usage.latest.memoryBytes())
                  .baseUnit("bytes")
                  .tags(tags)
                  .register(registry),
              FunctionCounter.builder(
                      "turnbase.sandbox.cpu", this, usage -> usage.latest.cpuMicros() / 1e6)
                  .baseUnit("seconds")
                  .tags(tags)
                  .register(registry));
    }
  }

  private final StatusSource source;
  private final MeterRegistry meters;
  private final Map<String, Room> rooms = new ConcurrentHashMap<>();
  private final Map<String, Usage> usages = new HashMap<>();
  private volatile boolean watching;
  private boolean warned;

  SandboxMonitor(StatusSource source, MeterRegistry meters) {
    this.source = source;
    this.meters = meters;
    Gauge.builder("turnbase.sandbox.watched", this, monitor -> monitor.watching ? 1 : 0)
        .register(meters);
  }

  void joined(String sandboxId, String sessionId, ContextKey key) {
    rooms.put(sandboxId, new Room(sessionId, key));
  }

  void closed(@Nullable String sandboxId) {
    Room room = sandboxId == null ? null : rooms.get(sandboxId);
    if (room != null) {
      room.closed = true;
    }
  }

  /** Asks the launcher once. Never fails: a room must not suffer because it cannot be watched. */
  synchronized void look() {
    // Before the launcher is asked: one closed later may still have to die.
    Set<String> over = new HashSet<>();
    rooms.forEach(
        (id, room) -> {
          if (room.closed) {
            over.add(id);
          }
        });
    LauncherStatus status;
    try {
      status = source.read();
    } catch (IOException e) {
      if (watching || !warned) {
        log.warn("The launcher does not tell how its sandboxes are doing", e);
      }
      warned = true;
      watching = false;
      forgetUsagesExcept(Set.of());
      return;
    }
    watching = true;
    for (Died death : status.died()) {
      Room room = rooms.remove(death.id());
      if (room != null) {
        report(death, room);
      }
    }
    Set<String> live = new HashSet<>();
    for (Live one : status.live()) {
      live.add(one.id());
      update(one);
    }
    forgetUsagesExcept(live);
    over.removeAll(live);
    rooms.keySet().removeAll(over);
  }

  private void report(Died death, Room room) {
    meters
        .counter(
            "turnbase.sandbox.died",
            game(room.key).and("reason", kind(death.reason()), "call", death.call()))
        .increment();
    log.warn(
        "Sandbox died {} {} {} {} {} {}",
        kv("reason", death.reason()),
        kv("call", death.call()),
        kv("sandboxId", death.id()),
        kv("sessionId", room.sessionId),
        kv("gameId", room.key.gameId()),
        kv("gameVersion", room.key.version()));
  }

  /** A game chooses its own exit code, so the code goes to the log and not into a metric's tag. */
  private static String kind(String reason) {
    if (!reason.startsWith("exit-")) {
      return reason;
    }
    // The JVM ends itself with 3 when its heap is full (-XX:+ExitOnOutOfMemoryError).
    return reason.equals("exit-3") ? "heap-full" : "exited";
  }

  private void update(Live one) {
    Room room = rooms.get(one.id());
    ContextKey key = room == null ? NO_GAME : room.key;
    Usage known = usages.get(one.id());
    if (known != null && (known.key.equals(key) || room == null)) {
      known.latest = one;
      return;
    }
    if (known != null) {
      known.meters.forEach(meters::remove);
    }
    usages.put(one.id(), new Usage(one, key, meters));
  }

  private void forgetUsagesExcept(Set<String> live) {
    usages
        .entrySet()
        .removeIf(
            entry -> {
              if (live.contains(entry.getKey())) {
                return false;
              }
              entry.getValue().meters.forEach(meters::remove);
              return true;
            });
  }

  private static Tags game(ContextKey key) {
    return Tags.of("gameId", key.gameId(), "gameVersion", key.version());
  }
}
