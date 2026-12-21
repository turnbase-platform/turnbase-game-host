package io.turnbase.gamehost.sandbox;

import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.ByteChannel;
import java.nio.channels.SocketChannel;
import java.nio.file.Path;

/**
 * Obtains a pipe to a blank sandbox. Opening takes no parameters, so a compromised Game Host cannot
 * ask the launcher for anything but one more sandbox; closing the pipe destroys the sandbox.
 */
@FunctionalInterface
interface SandboxConnector {

  ByteChannel open() throws IOException;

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
