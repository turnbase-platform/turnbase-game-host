package io.turnbase.gamehost.launcher;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import org.jspecify.annotations.Nullable;

/**
 * Accepts connections on a Unix socket and joins each one to a sandbox of its own: one connection,
 * one sandbox, one use. The client sends no parameters and its bytes are never interpreted here, so
 * the socket offers exactly one capability: talking to one more blank sandbox. The first bytes it
 * receives are the sandbox's id, written before anything the sandbox says.
 *
 * <p>A second socket tells how the sandboxes are doing ({@link LauncherStatus}). Nothing is read
 * from it.
 *
 * <p>A few sandboxes are kept booted. They hold no game yet, so any room can take any of them. They
 * come on top of the rooms the launcher has space for, so waiting sandboxes never refuse a room.
 */
public final class SandboxLauncher {

  static final Path CGROUP = Path.of("/sys/fs/cgroup");
  static final Path BUNDLES = Path.of("/run/bundles");

  /** More sandboxes than can die between two looks at the status. */
  private static final int DEATHS_KEPT = 500;

  private static final Path SPEC = Path.of("/etc/turnbase/sandbox.json");

  private final String specTemplate;
  private final int poolSize;
  private final Semaphore capacity;
  private final Semaphore refill = new Semaphore(0);
  private final LinkedBlockingDeque<Sandbox> pool = new LinkedBlockingDeque<>();
  private final Map<String, Sandbox> sandboxes = new ConcurrentHashMap<>();
  private final ArrayDeque<LauncherStatus.Died> died = new ArrayDeque<>();

  private SandboxLauncher(String specTemplate, int poolSize, int maxRooms) {
    this.specTemplate = specTemplate;
    this.poolSize = poolSize;
    this.capacity = new Semaphore(maxRooms + poolSize);
  }

  public static void main(String[] args) throws IOException {
    Path socket = socket();
    int poolSize = Integer.parseInt(setting("SANDBOX_POOL_SIZE", "2"));
    int maxRooms = Integer.parseInt(setting("SANDBOX_MAX", "50"));

    enableLimits();
    SandboxLauncher launcher = new SandboxLauncher(Files.readString(SPEC), poolSize, maxRooms);
    Thread.ofPlatform().name("pool").daemon().start(launcher::keepPoolFull);
    ServerSocketChannel status = listen(statusSocket());
    Thread.ofPlatform().name("status").daemon().start(() -> launcher.tellStatus(status));
    launcher.serve(socket);
  }

  static Path socket() {
    return Path.of(setting("SANDBOX_SOCKET", "/run/turnbase-sandbox/launcher.sock"));
  }

  /** Beside the other one, so that whoever may open that may open this. */
  private static Path statusSocket() {
    return socket().resolveSibling("status.sock");
  }

  private static String setting(String name, String fallback) {
    String value = System.getenv(name);
    return value == null || value.isBlank() ? fallback : value;
  }

  /**
   * cgroup v2 delegates controllers only from a group without processes, so the launcher moves
   * itself into a child first. Failing here stops the launcher: a sandbox without limits must not
   * exist.
   */
  private static void enableLimits() throws IOException {
    Path own = Files.createDirectories(CGROUP.resolve("launcher"));
    for (String pid : Files.readAllLines(CGROUP.resolve("cgroup.procs"))) {
      Files.writeString(own.resolve("cgroup.procs"), pid);
    }
    Files.writeString(CGROUP.resolve("cgroup.subtree_control"), "+cpu +memory +pids");
  }

  private static ServerSocketChannel listen(Path socket) throws IOException {
    Files.deleteIfExists(socket);
    ServerSocketChannel server = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
    server.bind(UnixDomainSocketAddress.of(socket));
    Files.setPosixFilePermissions(socket, PosixFilePermissions.fromString("rw-rw----"));
    return server;
  }

  /** One at a time: a client that does not read delays only this. */
  private void tellStatus(ServerSocketChannel server) {
    while (true) {
      try (SocketChannel client = server.accept();
          OutputStream out = Channels.newOutputStream(client)) {
        out.write(status().format().getBytes(StandardCharsets.US_ASCII));
      } catch (IOException e) {
        log("status not told: " + e);
      }
    }
  }

  /** The living are listed first: one that dies meanwhile is then in both lists, never in none. */
  private LauncherStatus status() {
    List<LauncherStatus.Live> live = sandboxes.values().stream().map(Sandbox::usage).toList();
    synchronized (died) {
      return new LauncherStatus(live, List.copyOf(died));
    }
  }

  private void serve(Path socket) throws IOException {
    try (ServerSocketChannel server = listen(socket)) {
      log("ready, pool=" + poolSize);
      while (true) {
        SocketChannel client = server.accept();
        Thread.ofPlatform().name("client").daemon().start(() -> join(client));
      }
    }
  }

  /** Copies bytes both ways until either side is gone, then destroys the sandbox. */
  private void join(SocketChannel client) {
    Sandbox sandbox = null;
    try (client) {
      sandbox = take();
      if (sandbox == null) {
        log("refused: no capacity left");
        return;
      }
      Sandbox taken = sandbox;
      OutputStream toRoom = Channels.newOutputStream(client);
      toRoom.write(taken.id().getBytes(StandardCharsets.US_ASCII));
      AtomicBoolean roomClosed = new AtomicBoolean();
      Thread.ofPlatform()
          .name("reply")
          .daemon()
          .start(
              () -> {
                copy(taken.process().getInputStream(), toRoom);
                // Before the room can notice, so that it finds the reason when it looks for it.
                if (!roomClosed.get()) {
                  died(taken);
                }
                closeQuietly(client);
              });
      roomClosed.set(copy(Channels.newInputStream(client), taken.process().getOutputStream()));
      if (roomClosed.get()) {
        log("sandbox ended id=" + taken.id() + " reason=room-closed");
      } else {
        died(taken);
      }
    } catch (IOException e) {
      log("connection without a sandbox: " + e);
    } finally {
      if (sandbox != null) {
        sandbox.destroy();
      }
    }
  }

  /** Both directions of a connection notice; the first one reports. */
  private void died(Sandbox sandbox) {
    synchronized (sandbox) {
      LauncherStatus.Died ending = sandbox.ending();
      synchronized (died) {
        if (died.contains(ending)) {
          return;
        }
        if (died.size() == DEATHS_KEPT) {
          died.removeFirst();
        }
        died.addLast(ending);
      }
      log(
          "sandbox ended id="
              + ending.id()
              + " reason="
              + ending.reason()
              + (ending.call().equals("-") ? "" : " call=" + ending.call()));
    }
  }

  /** True if {@code from} ended, false if either side failed. */
  private static boolean copy(InputStream from, OutputStream to) {
    byte[] buffer = new byte[1 << 16];
    try {
      for (int read = from.read(buffer); read >= 0; read = from.read(buffer)) {
        to.write(buffer, 0, read);
        to.flush();
      }
      return true;
    } catch (IOException e) {
      // One side is gone; the caller tears down the other.
      return false;
    }
  }

  private static void closeQuietly(SocketChannel channel) {
    try {
      channel.close();
    } catch (IOException e) {
      // Already closed.
    }
  }

  /** A booted sandbox if one is waiting, a new one otherwise, null at capacity. */
  private @Nullable Sandbox take() throws IOException {
    Sandbox pooled = pool.pollFirst();
    refill.release();
    while (pooled != null) {
      if (pooled.process().isAlive()) {
        return pooled;
      }
      pooled.destroy();
      pooled = pool.pollFirst();
    }
    return startNew();
  }

  private @Nullable Sandbox startNew() throws IOException {
    if (!capacity.tryAcquire()) {
      return null;
    }
    boolean started = false;
    try {
      Sandbox sandbox = Sandbox.start(specTemplate, BUNDLES, this::destroyed);
      sandboxes.put(sandbox.id(), sandbox);
      started = true;
      return sandbox;
    } finally {
      if (!started) {
        capacity.release();
      }
    }
  }

  private void destroyed(Sandbox sandbox) {
    sandboxes.remove(sandbox.id());
    capacity.release();
    refill.release();
  }

  /** Starts one at a time, so that refilling does not compete with the rooms being played. */
  private void keepPoolFull() {
    while (true) {
      try {
        while (pool.size() < poolSize) {
          Sandbox sandbox = startNew();
          if (sandbox == null) {
            break;
          }
          pool.addLast(sandbox);
        }
        refill.acquire();
        refill.drainPermits();
      } catch (IOException e) {
        log("pool not filled: " + e);
        pause();
      } catch (InterruptedException e) {
        return;
      }
    }
  }

  private static void pause() {
    try {
      Thread.sleep(1000);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  static void log(String message) {
    System.out.println(Instant.now() + " sandbox-launcher " + message);
  }
}
