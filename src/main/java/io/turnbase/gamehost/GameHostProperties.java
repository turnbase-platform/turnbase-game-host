package io.turnbase.gamehost;

import java.time.Duration;
import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.util.unit.DataSize;

/**
 * local-environment.md §7.8 — the whole Game Host tunable surface. {@code artifactCacheDir}/{@code
 * artifactCacheSizeLimit} back FR-LOAD-003/004. {@code advertisedAddress} is what {@code Register}
 * announces; it has no default and binds {@code null}. {@code drainPeriod} is how long a host that
 * received {@code SIGTERM} keeps serving its sessions, announced as draining, before it
 * deregisters; the Platform reassigns what remains.
 */
@ConfigurationProperties(prefix = "turnbase.gamehost")
public record GameHostProperties(
    Duration handlerTimeout,
    Duration contextIdleEviction,
    Duration redisUnavailableWindow,
    int retryLimit,
    Grpc grpc,
    String orchestrationAddress,
    String artifactCacheDir,
    DataSize artifactCacheSizeLimit,
    @Nullable String advertisedAddress,
    @DefaultValue("30s") Duration drainPeriod,
    @DefaultValue Sandbox sandbox) {

  /**
   * The launcher's Unix socket, how long a sandbox may take until it has loaded its game, and how
   * many game calls may last longer than a second at one time.
   */
  public record Sandbox(
      @DefaultValue("/run/turnbase-sandbox/launcher.sock") String socket,
      @DefaultValue("10s") Duration startTimeout,
      @DefaultValue("8") int maxSlowCalls) {}

  public record Grpc(int port, DataSize maxMessageSize) {}
}
