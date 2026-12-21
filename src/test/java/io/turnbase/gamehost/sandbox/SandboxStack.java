package io.turnbase.gamehost.sandbox;

import com.github.dockerjava.api.model.Bind;
import com.github.dockerjava.api.model.Capability;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.channels.SocketChannel;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;

/**
 * The sandbox image, built from this module's packaged classes and run with exactly the privileges
 * the deployment gives it. The launcher has no network, so a relay container carries its Unix
 * socket to the test's JVM, which may not share a kernel with the Docker daemon.
 */
public final class SandboxStack implements AutoCloseable {

  private static final String IMAGE = "turnbase/game-sandbox:it";
  private static final int RELAY_PORT = 7777;

  private final String volume = "sandbox-it-" + UUID.randomUUID();
  private final GenericContainer<?> launcher;
  private final GenericContainer<?> relay;

  @SuppressWarnings("resource") // closed in close()
  public SandboxStack(int poolSize) {
    buildImage();
    launcher =
        new GenericContainer<>(DockerImageName.parse(IMAGE))
            .withNetworkMode("none")
            .withEnv("SANDBOX_POOL_SIZE", String.valueOf(poolSize))
            .withTmpFs(Map.of("/run/runsc", "", "/run/bundles", "", "/tmp", ""))
            .withCreateContainerCmdModifier(
                command ->
                    java.util.Objects.requireNonNull(command.getHostConfig())
                        .withReadonlyRootfs(true)
                        .withBinds(Bind.parse(volume + ":/run/turnbase-sandbox"))
                        .withCapDrop(Capability.ALL)
                        .withCapAdd(
                            Capability.SYS_ADMIN,
                            Capability.SYS_CHROOT,
                            Capability.SETUID,
                            Capability.SETGID,
                            Capability.SETPCAP,
                            Capability.SYS_PTRACE)
                        .withSecurityOpts(
                            List.of(
                                "seccomp=unconfined",
                                "apparmor=unconfined",
                                "writable-cgroups=true")))
            .waitingFor(Wait.forLogMessage(".*sandbox-launcher ready.*", 1));
    relay =
        new GenericContainer<>(DockerImageName.parse("alpine/socat:1.8.0.3"))
            .withExposedPorts(RELAY_PORT)
            .withCreateContainerCmdModifier(
                command ->
                    java.util.Objects.requireNonNull(command.getHostConfig())
                        .withBinds(Bind.parse(volume + ":/socket")))
            .withCommand(
                "TCP-LISTEN:" + RELAY_PORT + ",fork,reuseaddr",
                "UNIX-CONNECT:/socket/launcher.sock");
    launcher.start();
    relay.start();
  }

  /** Testcontainers' own image builder does not speak BuildKit, which the Dockerfile needs. */
  private static void buildImage() {
    try {
      Process build =
          new ProcessBuilder("docker", "build", "-q", "-f", "sandbox/Dockerfile", "-t", IMAGE, ".")
              .inheritIO()
              .start();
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

  public SandboxGameRuntime newRuntime(Duration callTimeout) {
    return new SandboxGameRuntime(
        () ->
            SocketChannel.open(
                new InetSocketAddress(relay.getHost(), relay.getMappedPort(RELAY_PORT))),
        Duration.ofSeconds(10),
        callTimeout,
        Duration.ofMinutes(5),
        new SimpleMeterRegistry(),
        System::nanoTime);
  }

  /**
   * The ids of all sandboxes that have a cgroup, a bundle or runsc state in the launcher's
   * container, living or not.
   */
  public Set<String> traces() {
    return new TreeSet<>(
        lines(
            "ls /sys/fs/cgroup /run/bundles /run/runsc"
                + " | grep -oE '^s[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}' || true"));
  }

  /** How many sandboxes the launcher has seen end for {@code reason}. */
  public long endings(String reason) {
    return launcher.getLogs().lines().filter(line -> line.endsWith("reason=" + reason)).count();
  }

  private List<String> lines(String script) {
    try {
      return launcher.execInContainer("sh", "-c", script).getStdout().lines().toList();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }

  @Override
  public void close() {
    relay.close();
    launcher.close();
    DockerClientFactory.lazyClient().removeVolumeCmd(volume).exec();
  }
}
