package io.turnbase.gamehost;

import java.time.Duration;
import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.util.unit.DataSize;

/**
 * local-environment.md §7.8 — the whole Game Host tunable surface, including {@code grpc.port}
 * (IMP-GATE-17). {@code sdkJarPath} is the guest classpath's non-game entry (game-host-internals.md
 * §4.2's {@code guestBridgeJar}) — a filesystem path provisioned into the image, the same pattern
 * as {@code guestJavaHome}, not a Maven dependency (IMP-M3-03 ships the real jar; this item only
 * builds the classpath composition). {@code artifactCacheDir}/{@code artifactCacheSizeLimit} back
 * FR-LOAD-003/004. {@code bootTimeout} bounds a guest context's first call, where Espresso boots; a
 * boot still running after it is a wedge and the host exits (ADR-0018). {@code wedgeMarker} is the
 * file a wedged host writes for {@code docker/supervise.sh} (IMP-M16-02). {@code advertisedAddress}
 * is what {@code Register} announces; it has no default and binds {@code null} (IMP-M15-05). {@code
 * warmupEnabled} switches on the throwaway warm-up context, which is off by default: a second
 * Espresso boot in one JVM wedges about one start in four, and the warm-up is that second boot
 * (IMP-M16-03). {@code maxConcurrentBoots} caps the guest boots running at once; the rest queue and
 * their {@code bootTimeout} starts when they get a permit (IMP-M16-04). {@code drainPeriod} is how
 * long a host that received {@code SIGTERM} keeps serving its sessions, announced as draining,
 * before it deregisters; the Platform reassigns what remains (IMP-M18-13). {@code
 * maxContextCreations} is how many Espresso contexts one JVM can create in its lifetime, twelve on
 * glibc (game-host-internals.md §18 {@code OQ-6}); a host that has spent them retires.
 */
@ConfigurationProperties(prefix = "turnbase.gamehost")
public record GameHostProperties(
    Duration handlerTimeout,
    Duration interruptEscalationGrace,
    Duration contextIdleEviction,
    String memoryPressureThreshold,
    Duration redisUnavailableWindow,
    int retryLimit,
    Grpc grpc,
    String guestJavaHome,
    String orchestrationAddress,
    String sdkJarPath,
    String artifactCacheDir,
    DataSize artifactCacheSizeLimit,
    @DefaultValue("20s") Duration bootTimeout,
    @DefaultValue("/tmp/turnbase-wedged") String wedgeMarker,
    @DefaultValue("false") boolean warmupEnabled,
    @DefaultValue("2") int maxConcurrentBoots,
    @Nullable String advertisedAddress,
    @DefaultValue("30s") Duration drainPeriod,
    @DefaultValue("12") int maxContextCreations,
    @DefaultValue("espresso") Runtime runtime,
    @DefaultValue Sandbox sandbox) {

  /** What executes game code. {@code SANDBOX} never falls back to {@code ESPRESSO}. */
  public enum Runtime {
    ESPRESSO,
    SANDBOX
  }

  /**
   * The launcher's Unix socket, how long a sandbox may take until it has loaded its game, and how
   * many game calls may last longer than a second at one time.
   */
  public record Sandbox(
      @DefaultValue("/run/turnbase-sandbox/launcher.sock") String socket,
      @DefaultValue("10s") Duration startTimeout,
      @DefaultValue("8") int maxSlowCalls) {}

  public record Grpc(int port, DataSize maxMessageSize) {}

  /**
   * FR-CTX-010's interpretation of {@link #memoryPressureThreshold}: a percentage string (e.g.
   * {@code "80%"}) as the fraction {@code GameContextManager} compares against current heap usage.
   */
  public double memoryPressureFraction() {
    String value = memoryPressureThreshold.strip();
    if (!value.endsWith("%")) {
      throw new IllegalArgumentException(
          "turnbase.gamehost.memory-pressure-threshold must end with '%', got: "
              + memoryPressureThreshold);
    }
    return Double.parseDouble(value.substring(0, value.length() - 1)) / 100.0;
  }
}
