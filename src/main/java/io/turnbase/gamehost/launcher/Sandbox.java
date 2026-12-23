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
import java.util.function.Consumer;
import org.jspecify.annotations.Nullable;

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

  /**
   * gVisor's log goes to a pipe of its own, apart from what the game prints, and only from the
   * process that holds the game. Nothing but this log names a forbidden call.
   */
  private static final List<String> LOG_APART = List.of("/usr/local/bin/launch", "--log-apart");

  private static final List<String> LOG =
      List.of("--debug", "--debug-command=boot", "--debug-log=/proc/self/fd/3");

  /** Several times what gVisor writes between a forbidden call and its own end. */
  private static final int LOG_KEPT = 1 << 16;

  private static final int SIGKILL = 9;
  private static final int SIGSYS = 31;

  private final String id;
  private final Path bundle;
  private final Process process;
  private final LogTail log = new LogTail(LOG_KEPT);
  private final Thread logReader;
  private final Consumer<Sandbox> onDestroyed;
  private final AtomicBoolean destroyed = new AtomicBoolean();

  private LauncherStatus.Live usage;
  private LauncherStatus.@Nullable Died ending;

  private Sandbox(String id, Path bundle, Process process, Consumer<Sandbox> onDestroyed) {
    this.id = id;
    this.bundle = bundle;
    this.process = process;
    this.onDestroyed = onDestroyed;
    this.usage = new LauncherStatus.Live(id, 0, 0);
    this.logReader =
        Thread.ofPlatform().name("log").daemon().start(() -> log.drain(process.getErrorStream()));
  }

  /** Every sandbox starts from the same specification; only its id and its cgroup differ. */
  static Sandbox start(String specTemplate, Path bundles, Consumer<Sandbox> onDestroyed)
      throws IOException {
    String id = "s" + UUID.randomUUID();
    Path bundle = Files.createDirectories(bundles.resolve(id));
    Files.writeString(
        bundle.resolve("config.json"), specTemplate.replace("@ID@", id), StandardCharsets.UTF_8);
    List<String> command = new ArrayList<>(LOG_APART);
    command.addAll(RUNSC);
    command.addAll(LOG);
    command.addAll(List.of("run", "--bundle=" + bundle, id));
    return new Sandbox(id, bundle, new ProcessBuilder(command).start(), onDestroyed);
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
  synchronized LauncherStatus.Died ending() {
    if (ending == null) {
      String reason = exitReason();
      boolean forbidden = reason.equals("forbidden-syscall");
      ending = new LauncherStatus.Died(id, reason, forbidden ? forbiddenCall() : "-");
    }
    return ending;
  }

  private String exitReason() {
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

  private String forbiddenCall() {
    try {
      logReader.join(500);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    return log.forbiddenCall();
  }

  /** What the sandbox uses now, or what it used when its cgroup was last there. */
  LauncherStatus.Live usage() {
    Path cgroup = SandboxLauncher.CGROUP.resolve(id);
    try {
      long memory = Long.parseLong(Files.readString(cgroup.resolve("memory.current")).strip());
      String cpu = Files.readAllLines(cgroup.resolve("cpu.stat")).getFirst();
      long micros = Long.parseLong(cpu.substring("usage_usec ".length()));
      usage = new LauncherStatus.Live(id, memory, micros);
    } catch (IOException | RuntimeException e) {
      // Not there yet, or no more.
    }
    return usage;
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
      onDestroyed.accept(this);
    }
  }

  private static List<String> runsc(String... arguments) {
    List<String> command = new ArrayList<>(RUNSC);
    command.addAll(List.of(arguments));
    return command;
  }
}
