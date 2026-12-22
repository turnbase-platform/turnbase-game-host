package io.turnbase.gamehost.launcher;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** One gVisor sandbox. Its standard input and output are the only way in or out. */
final class Sandbox {

  static final Path RUNSC_STATE = Path.of("/run/runsc");
  static final String ID_PATTERN = "s[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}";
  static final int ID_LENGTH = 37;

  /**
   * No network and no sockets shared with the host; the root file system is served read-only by a
   * separate process rather than through descriptors held by the sandbox itself.
   */
  private static final List<String> RUNSC =
      List.of(
          "/usr/local/bin/runsc",
          "--root=" + RUNSC_STATE,
          "--platform=systrap",
          "--network=none",
          "--host-uds=none",
          "--host-fifo=none",
          "--overlay2=none",
          "--directfs=false");

  private static final int SIGKILL = 9;
  private static final int SIGSYS = 31;

  private final String id;
  private final Path bundle;
  private final Process process;
  private final Runnable onDestroyed;
  private final AtomicBoolean destroyed = new AtomicBoolean();

  private Sandbox(String id, Path bundle, Process process, Runnable onDestroyed) {
    this.id = id;
    this.bundle = bundle;
    this.process = process;
    this.onDestroyed = onDestroyed;
  }

  /** Every sandbox starts from the same specification; only its id and its cgroup differ. */
  static Sandbox start(String specTemplate, Path bundles, Runnable onDestroyed) throws IOException {
    String id = "s" + UUID.randomUUID();
    Path bundle = Files.createDirectories(bundles.resolve(id));
    Files.writeString(
        bundle.resolve("config.json"), specTemplate.replace("@ID@", id), StandardCharsets.UTF_8);
    Process process =
        new ProcessBuilder(runsc("run", "--bundle=" + bundle, id))
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start();
    return new Sandbox(id, bundle, process, onDestroyed);
  }

  String id() {
    return id;
  }

  Process process() {
    return process;
  }

  /**
   * Why a sandbox ended before its room did, in one word for logs and alerts. gVisor reports it
   * through its exit status, so the game cannot influence it other than by what it does.
   */
  String ending() {
    try {
      if (!process.waitFor(500, TimeUnit.MILLISECONDS)) {
        return "cut-off";
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return "unknown";
    }
    return switch (process.exitValue()) {
      case 128 + SIGSYS -> "forbidden-syscall";
      case 128 + SIGKILL -> "limit-exceeded";
      default -> "exit-" + process.exitValue();
    };
  }

  /** Kills everything in the sandbox and removes its traces. Runs once. */
  void destroy() {
    if (!destroyed.compareAndSet(false, true)) {
      return;
    }
    try {
      // `delete --force` also covers a sandbox that is still being created by `run`.
      for (int attempt = 0; attempt < 3; attempt++) {
        Process delete =
            new ProcessBuilder(runsc("delete", "--force", id))
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start();
        delete.waitFor(10, TimeUnit.SECONDS);
        if (process.waitFor(2, TimeUnit.SECONDS)) {
          break;
        }
      }
      process.destroyForcibly();
      Files.deleteIfExists(bundle.resolve("config.json"));
      Files.deleteIfExists(bundle);
    } catch (IOException e) {
      SandboxLauncher.log("sandbox " + id + " was not cleaned up: " + e);
    } catch (InterruptedException e) {
      process.destroyForcibly();
      Thread.currentThread().interrupt();
    } finally {
      onDestroyed.run();
    }
  }

  private static List<String> runsc(String... arguments) {
    List<String> command = new ArrayList<>(RUNSC);
    command.addAll(List.of(arguments));
    return command;
  }
}
