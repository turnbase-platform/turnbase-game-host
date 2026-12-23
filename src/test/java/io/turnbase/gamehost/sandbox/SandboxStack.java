package io.turnbase.gamehost.sandbox;

import com.github.dockerjava.api.model.Bind;
import com.github.dockerjava.api.model.Capability;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.turnbase.gamehost.runtime.CallLimits;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.Container;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.lifecycle.Startables;
import org.testcontainers.utility.DockerImageName;
import org.yaml.snakeyaml.Yaml;

/**
 * The sandbox image, built from this module's packaged classes and run with exactly the privileges
 * the deployment gives it. The launcher has no network, so a relay container carries its Unix
 * socket to the test's JVM, which may not share a kernel with the Docker daemon.
 */
public final class SandboxStack implements AutoCloseable {

  static final String IMAGE = "turnbase/game-sandbox:it";
  private static final int RELAY_PORT = 7777;

  private final String volume = "sandbox-it-" + UUID.randomUUID();
  private final GenericContainer<?> launcher;
  private final GenericContainer<?> relay;
  private final GenericContainer<?> statusRelay;

  public SandboxStack(int poolSize) {
    this(poolSize, 50);
  }

  @SuppressWarnings("resource") // closed in close()
  SandboxStack(int poolSize, int maxRooms) {
    buildImage();
    launcher =
        confined(IMAGE, volume)
            .withEnv("SANDBOX_POOL_SIZE", String.valueOf(poolSize))
            .withEnv("SANDBOX_MAX", String.valueOf(maxRooms))
            .waitingFor(Wait.forLogMessage(".*sandbox-launcher ready.*", 1));
    relay = relay(volume, "launcher.sock");
    statusRelay = relay(volume, "status.sock");
    launcher.start();
    Startables.deepStart(relay, statusRelay).join();
  }

  @SuppressWarnings("resource") // closed in close()
  private static GenericContainer<?> relay(String volume, String socket) {
    return new GenericContainer<>(DockerImageName.parse("alpine/socat:1.8.0.3"))
        .withExposedPorts(RELAY_PORT)
        .withCreateContainerCmdModifier(
            command ->
                java.util.Objects.requireNonNull(command.getHostConfig())
                    .withBinds(Bind.parse(volume + ":/socket")))
        .withCommand(
            "TCP-LISTEN:" + RELAY_PORT + ",fork,reuseaddr", "UNIX-CONNECT:/socket/" + socket);
  }

  private static SandboxConnector through(GenericContainer<?> relay) {
    return () ->
        SocketChannel.open(new InetSocketAddress(relay.getHost(), relay.getMappedPort(RELAY_PORT)));
  }

  /** A container with exactly the privileges the deployment gives the launcher. */
  static GenericContainer<?> confined(String image, String volume) {
    Map<String, Object> service = launcherService();
    return new GenericContainer<>(DockerImageName.parse(image))
        .withNetworkMode((String) service.get("network_mode"))
        .withTmpFs(
            strings(service, "tmpfs").stream().collect(Collectors.toMap(path -> path, path -> "")))
        .withCreateContainerCmdModifier(
            command ->
                java.util.Objects.requireNonNull(command.getHostConfig())
                    // As Kubernetes' fsGroup does.
                    .withGroupAdd(List.of("999"))
                    .withReadonlyRootfs((Boolean) service.get("read_only"))
                    .withBinds(Bind.parse(volume + ":/run/turnbase-sandbox"))
                    .withCapDrop(capabilities(service, "cap_drop"))
                    .withCapAdd(capabilities(service, "cap_add"))
                    .withSecurityOpts(securityOptions(service)));
  }

  /** The definition the deployment uses, so that the two cannot differ. */
  @SuppressWarnings("unchecked")
  private static Map<String, Object> launcherService() {
    Map<String, Map<String, Map<String, Object>>> compose =
        new Yaml().load(read(Path.of("sandbox/launcher.yml")));
    return required(required(compose, "services"), "game-sandbox");
  }

  private static <T> T required(Map<String, T> map, String key) {
    return java.util.Objects.requireNonNull(map.get(key), key);
  }

  @SuppressWarnings("unchecked")
  private static List<String> strings(Map<String, Object> service, String key) {
    return (List<String>) required(service, key);
  }

  private static Capability[] capabilities(Map<String, Object> service, String key) {
    return strings(service, key).stream().map(Capability::valueOf).toArray(Capability[]::new);
  }

  /** The daemon takes the seccomp profile itself, compose its path. */
  private static List<String> securityOptions(Map<String, Object> service) {
    return strings(service, "security_opt").stream()
        .map(
            option ->
                option.startsWith("seccomp=")
                    ? "seccomp=" + read(Path.of(option.substring("seccomp=".length())))
                    : option)
        .toList();
  }

  private static String read(Path file) {
    try {
      return Files.readString(file);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** Testcontainers' own image builder does not speak BuildKit, which the Dockerfile needs. */
  static void buildImage() {
    build(List.of("docker", "build", "-q", "-f", "sandbox/Dockerfile", "-t", IMAGE, "."), "");
  }

  static void build(List<String> command, String input) {
    try {
      Process build =
          new ProcessBuilder(command)
              .redirectOutput(ProcessBuilder.Redirect.INHERIT)
              .redirectError(ProcessBuilder.Redirect.INHERIT)
              .start();
      try (OutputStream stdin = build.getOutputStream()) {
        stdin.write(input.getBytes(StandardCharsets.UTF_8));
      }
      if (!build.waitFor(5, TimeUnit.MINUTES) || build.exitValue() != 0) {
        throw new IllegalStateException("the sandbox image was not built");
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }

  public SandboxGameRuntime newRuntime(CallLimits limits) {
    return newRuntime(limits, new SimpleMeterRegistry());
  }

  public SandboxGameRuntime newRuntime(CallLimits limits, MeterRegistry meters) {
    return new SandboxGameRuntime(
        through(relay),
        SandboxConnector.statusOf(through(statusRelay), Duration.ofSeconds(2)),
        Duration.ofSeconds(10),
        limits,
        Duration.ofMinutes(5),
        meters,
        System::nanoTime);
  }

  /**
   * The ids of all sandboxes that have a cgroup, a bundle or runsc state in the launcher's
   * container, living or not.
   */
  public Set<String> traces() {
    try {
      Container.ExecResult check =
          launcher.execInContainer(
              "/rootfs/jre/bin/java",
              "-cp",
              "/opt/launcher/classes",
              "io.turnbase.gamehost.launcher.LauncherCheck");
      if (check.getExitCode() != 0) {
        throw new IllegalStateException("the launcher's check failed: " + check.getStderr());
      }
      return check.getStdout().lines().collect(Collectors.toCollection(TreeSet::new));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }

  /** What the host's schedule does every few seconds. */
  public static void watch(SandboxGameRuntime runtime) {
    runtime.watch();
  }

  /** How many sandboxes the launcher has seen end for {@code reason}. */
  public long endings(String reason) {
    return launcher
        .getLogs()
        .lines()
        .filter(line -> (line + " ").contains(" reason=" + reason + " "))
        .count();
  }

  @Override
  public void close() {
    relay.close();
    statusRelay.close();
    launcher.close();
    DockerClientFactory.lazyClient().removeVolumeCmd(volume).exec();
  }
}
