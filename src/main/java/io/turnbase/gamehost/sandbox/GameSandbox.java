package io.turnbase.gamehost.sandbox;

import io.turnbase.gamehost.launcher.LauncherStatus;
import io.turnbase.gamehost.runtime.CallLimits;
import io.turnbase.gamehost.runtime.CodeLoadFailedException;
import io.turnbase.gamehost.runtime.GameBridge;
import io.turnbase.gamehost.runtime.GameCallFailedException;
import io.turnbase.gamehost.wire.SandboxWire;
import io.turnbase.gamehost.wire.SandboxWire.MalformedReplyException;
import io.turnbase.gamehost.wire.SandboxWire.Op;
import io.turnbase.gamehost.wire.SandboxWire.Reply;
import io.turnbase.grpc.gamehost.v1.GameFailureKind;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.channels.ByteChannel;
import java.nio.channels.Channels;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import org.jspecify.annotations.Nullable;

/**
 * The trusted end of one sandbox's pipe. Any call that does not produce one well-formed reply in
 * time closes the pipe, which destroys the sandbox: a guest that misbehaved once is never asked
 * again.
 */
final class GameSandbox implements GameBridge, AutoCloseable {

  /** Why a sandbox was closed; the first reason wins. The name is the metric's tag value. */
  enum Closed {
    ROOM_ENDED,
    IDLE,
    HOST_STOPPED,
    TIMEOUT,
    /** Slow while too many other calls were. */
    SLOW_LIMIT,
    CRASHED,
    MALFORMED_REPLY
  }

  private final ByteChannel channel;
  private final DataInputStream in;
  private final DataOutputStream out;
  private final ScheduledExecutorService timer;
  private final CallLimits limits;
  private final BiConsumer<GameSandbox, Closed> onClose;
  private final AtomicReference<Closed> closed = new AtomicReference<>();
  private int nextId = 1;
  private volatile @Nullable String id;

  GameSandbox(
      ByteChannel channel,
      ScheduledExecutorService timer,
      CallLimits limits,
      BiConsumer<GameSandbox, Closed> onClose) {
    this.channel = channel;
    this.in = new DataInputStream(new BufferedInputStream(Channels.newInputStream(channel)));
    this.out = new DataOutputStream(new BufferedOutputStream(Channels.newOutputStream(channel)));
    this.timer = timer;
    this.limits = limits;
    this.onClose = onClose;
  }

  /** Hands the sandbox its game. No game code runs yet, so a failure here is not the game's. */
  void load(byte[] jar, Duration timeout) {
    id = within(timeout, this::readId);
    Reply reply = exchange(timeout, Op.LOAD, jar);
    if (reply.status() != SandboxWire.Status.OK) {
      throw new CodeLoadFailedException(reply.text());
    }
  }

  /** The launcher writes it before it lets the sandbox say anything, so it is not the game's. */
  private String readId() throws IOException {
    String text = new String(in.readNBytes(LauncherStatus.idLength()), StandardCharsets.US_ASCII);
    if (!LauncherStatus.isId(text)) {
      throw new IOException("the launcher gave no sandbox");
    }
    return text;
  }

  /** The launcher's name for this sandbox, null before it is known. */
  @Nullable String id() {
    return id;
  }

  @Override
  public String createSession(
      String sessionId, String entryPointFqcn, String teamsJson, String parametersJson) {
    return call(Op.CREATE_SESSION, sessionId, entryPointFqcn, teamsJson, parametersJson);
  }

  @Override
  public void restoreSession(String sessionId, String entryPointFqcn) {
    call(Op.RESTORE_SESSION, sessionId, entryPointFqcn);
  }

  @Override
  public String processAction(
      String sessionId, String stateJson, String playerJson, String payloadJson) {
    return call(Op.ACTION, sessionId, stateJson, playerJson, payloadJson);
  }

  @Override
  public String processPlayerJoined(String sessionId, String stateJson, String playerJson) {
    return call(Op.PLAYER_JOINED, sessionId, stateJson, playerJson);
  }

  @Override
  public String processPlayerLeft(
      String sessionId, String stateJson, String playerJson, String reason) {
    return call(Op.PLAYER_LEFT, sessionId, stateJson, playerJson, reason);
  }

  @Override
  public String resync(String sessionId, String stateJson, String viewerJson, String role) {
    return call(Op.RESYNC, sessionId, stateJson, viewerJson, role);
  }

  private String call(Op op, String... arguments) {
    byte[][] bytes = new byte[arguments.length][];
    for (int i = 0; i < arguments.length; i++) {
      bytes[i] = arguments[i].getBytes(StandardCharsets.UTF_8);
    }
    Reply reply = exchangeWithGame(op, bytes);
    return switch (reply.status()) {
      case OK -> reply.text();
      case CODE_LOAD_ERROR -> {
        // Only the calls that load the game may report this; from any other it is a failed handler,
        // whatever the guest claims.
        if (op == Op.CREATE_SESSION || op == Op.RESTORE_SESSION) {
          throw new CodeLoadFailedException(reply.text());
        }
        throw handlerFailed(reply);
      }
      case UNEXPECTED_ERROR -> throw handlerFailed(reply);
    };
  }

  private static GameCallFailedException handlerFailed(Reply reply) {
    return new GameCallFailedException(
        GameFailureKind.GAME_FAILURE_KIND_HANDLER_EXCEPTION, reply.text());
  }

  /** Game code runs, so the call is slow at the game's will and counts against the limit. */
  private Reply exchangeWithGame(Op op, byte[]... arguments) {
    try (CallLimits.Call call = limits.begin()) {
      ScheduledFuture<?> slow =
          timer.schedule(
              () -> {
                if (!call.mayGoOn()) {
                  close(Closed.SLOW_LIMIT);
                }
              },
              limits.slowAfter().toNanos(),
              TimeUnit.NANOSECONDS);
      try {
        return exchange(limits.timeout(), op, arguments);
      } finally {
        slow.cancel(false);
      }
    }
  }

  private synchronized Reply exchange(Duration timeout, Op op, byte[]... arguments) {
    int request = nextId++;
    return within(
        timeout,
        () -> {
          SandboxWire.writeRequest(out, request, op, arguments);
          return SandboxWire.readReply(in, request, SandboxWire.MAX_REPLY_BYTES);
        });
  }

  private interface PipeUse<T> {
    T run() throws IOException;
  }

  private <T> T within(Duration timeout, PipeUse<T> use) {
    ScheduledFuture<?> deadline =
        timer.schedule(() -> close(Closed.TIMEOUT), timeout.toNanos(), TimeUnit.NANOSECONDS);
    try {
      return use.run();
    } catch (MalformedReplyException e) {
      close(Closed.MALFORMED_REPLY);
      throw failure(e);
    } catch (IOException e) {
      close(Closed.CRASHED);
      throw failure(e);
    } finally {
      deadline.cancel(false);
    }
  }

  private GameCallFailedException failure(IOException cause) {
    return switch (Objects.requireNonNull(closed.get())) {
      case TIMEOUT, SLOW_LIMIT ->
          new GameCallFailedException(
              GameFailureKind.GAME_FAILURE_KIND_TIMEOUT, "the game did not answer in time");
      case MALFORMED_REPLY ->
          new GameCallFailedException(
              GameFailureKind.GAME_FAILURE_KIND_MALFORMED_OUTPUT,
              String.valueOf(cause.getMessage()));
      case ROOM_ENDED, IDLE, HOST_STOPPED, CRASHED ->
          new GameCallFailedException(
              GameFailureKind.GAME_FAILURE_KIND_CONTEXT_CRASH, "the game's sandbox is gone");
    };
  }

  boolean isOpen() {
    return closed.get() == null;
  }

  @Override
  public void close() {
    close(Closed.ROOM_ENDED);
  }

  /** Never blocks on a call in progress; that call fails with the reason given here. */
  void close(Closed reason) {
    if (!closed.compareAndSet(null, reason)) {
      return;
    }
    try {
      channel.close();
    } catch (IOException e) {
      // The pipe is gone either way, and with it the sandbox.
    }
    onClose.accept(this, reason);
  }
}
