package io.turnbase.gamehost.sandbox;

import io.turnbase.gamehost.launcher.LauncherStatus;
import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.ByteChannel;
import java.nio.channels.Channels;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * Obtains a pipe to a blank sandbox. Opening takes no parameters, so a compromised Game Host cannot
 * ask the launcher for anything but one more sandbox; closing the pipe destroys the sandbox.
 */
@FunctionalInterface
interface SandboxConnector {

  /** Ten times what a full launcher has to say. */
  int MAX_STATUS_BYTES = 1 << 20;

  ByteChannel open() throws IOException;

  /** The launcher's other socket: a connection gives the state of all sandboxes, once. */
  static SandboxMonitor.StatusSource statusOf(SandboxConnector statusSocket, Duration timeout) {
    return () -> {
      try (ByteChannel channel = statusSocket.open()) {
        // A launcher that hangs must not hold the caller; closing the channel ends the read.
        CompletableFuture<Void> deadline =
            CompletableFuture.runAsync(
                () -> closeQuietly(channel),
                CompletableFuture.delayedExecutor(timeout.toMillis(), TimeUnit.MILLISECONDS));
        try {
          byte[] text = Channels.newInputStream(channel).readNBytes(MAX_STATUS_BYTES);
          return LauncherStatus.parse(new String(text, StandardCharsets.US_ASCII));
        } finally {
          deadline.cancel(false);
        }
      }
    };
  }

  private static void closeQuietly(ByteChannel channel) {
    try {
      channel.close();
    } catch (IOException e) {
      // Closed either way.
    }
  }

  /** The launcher's Unix socket: one connection is one sandbox. */
  static SandboxConnector unixSocket(Path socket) {
    return () -> {
      SocketChannel channel = SocketChannel.open(StandardProtocolFamily.UNIX);
      try {
        channel.connect(UnixDomainSocketAddress.of(socket));
        return channel;
      } catch (IOException e) {
        channel.close();
        throw e;
      }
    };
  }
}
