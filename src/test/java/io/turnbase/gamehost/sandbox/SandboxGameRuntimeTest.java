package io.turnbase.gamehost.sandbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.turnbase.gamehost.launcher.LauncherStatus;
import io.turnbase.gamehost.runtime.CallLimits;
import io.turnbase.gamehost.runtime.CodeLoadFailedException;
import io.turnbase.gamehost.runtime.ContextKey;
import io.turnbase.gamehost.runtime.GameBridge;
import io.turnbase.gamehost.runtime.GameCallFailedException;
import io.turnbase.gamehost.runtime.GameRuntimeUnavailableException;
import io.turnbase.gamehost.sandbox.GameSandbox.Closed;
import io.turnbase.gamehost.wire.SandboxWire;
import io.turnbase.gamehost.wire.SandboxWire.Op;
import io.turnbase.gamehost.wire.SandboxWire.Request;
import io.turnbase.gamehost.wire.SandboxWire.Status;
import io.turnbase.grpc.gamehost.v1.GameFailureKind;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The trusted end of the pipe against scripted guests, over a real Unix socket. */
class SandboxGameRuntimeTest {

  private static final ContextKey KEY = new ContextKey("game", "1.0.0");
  private static final Duration IDLE = Duration.ofMinutes(5);

  /** What the process on the other side does with one request. */
  private interface Guest {
    void handle(Request request, DataOutputStream out, SocketChannel pipe) throws IOException;
  }

  @TempDir private Path directory;
  private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
  private final AtomicInteger connections = new AtomicInteger();
  private final AtomicInteger closedByHost = new AtomicInteger();
  private final AtomicLong nanos = new AtomicLong();
  private volatile Guest guest = SandboxGameRuntimeTest::echo;
  private volatile LauncherStatus status = new LauncherStatus(List.of(), List.of());
  private volatile String sandboxId = "s00000000-0000-0000-0000-000000000001";
  private CallLimits limits = new CallLimits(Duration.ofMillis(300), Duration.ofMillis(100), 8);
  private Path jar;
  private Path socket;
  private ServerSocketChannel server;
  private SandboxGameRuntime runtime;

  @BeforeEach
  void startLauncher() throws IOException {
    jar = Files.writeString(directory.resolve("game.jar"), "jar bytes");
    socket = directory.resolve("s.sock");
    server = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
    server.bind(UnixDomainSocketAddress.of(socket));
    runtime = newRuntime();
    Thread.ofVirtual().start(this::accept);
  }

  @AfterEach
  void stop() throws IOException {
    runtime.close();
    server.close();
  }

  private void restartWith(CallLimits newLimits) {
    runtime.close();
    limits = newLimits;
    runtime = newRuntime();
  }

  private SandboxGameRuntime newRuntime() {
    return new SandboxGameRuntime(
        SandboxConnector.unixSocket(socket),
        () -> status,
        Duration.ofSeconds(5),
        limits,
        IDLE,
        meters,
        nanos::get);
  }

  @Test
  void aRoomKeepsItsSandboxAndEveryRoomHasItsOwn() {
    GameBridge first = runtime.bridge("room-1", KEY, jar);

    assertThat(first.processAction("room-1", "state", "player", "payload"))
        .isEqualTo("ACTION:room-1");
    assertThat(runtime.bridge("room-1", KEY, jar)).isSameAs(first);
    assertThat(runtime.bridge("room-2", KEY, jar)).isNotSameAs(first);
    assertThat(connections).hasValue(2);
    assertThat(meters.get("turnbase.sandbox.live").gauge().value()).isEqualTo(2);
  }

  @Test
  void everyCallCrossesThePipe() {
    GameBridge bridge = runtime.bridge("r", KEY, jar);

    assertThat(bridge.createSession("r", "Game", "[]", "{}")).isEqualTo("CREATE_SESSION:r");
    bridge.restoreSession("r", "Game");
    assertThat(bridge.processPlayerJoined("r", "s", "p")).isEqualTo("PLAYER_JOINED:r");
    assertThat(bridge.processPlayerLeft("r", "s", "p", "LEFT")).isEqualTo("PLAYER_LEFT:r");
    assertThat(bridge.resync("r", "s", "v", "PLAYER")).isEqualTo("RESYNC:r");
  }

  @Test
  void disposingARoomDestroysItsSandbox() {
    runtime.bridge("r", KEY, jar);
    runtime.sessionStarted("r", KEY);
    assertThat(runtime.holds("r")).isTrue();
    assertThat(runtime.liveContextKeys()).containsExactly(KEY);

    runtime.dispose("r", KEY);
    runtime.dispose("r", KEY);
    runtime.sessionEnded("r", KEY);

    assertThat(runtime.holds("r")).isFalse();
    assertThat(runtime.activeSessionCount()).isZero();
    assertThat(closed("ROOM_ENDED")).isEqualTo(1);
    awaitClosedByHost(1);
  }

  @Test
  void abortingARoomEndsTheCallInProgressAndAnUnknownRoomIsIgnored() throws Exception {
    CountDownLatch asked = new CountDownLatch(1);
    GameBridge bridge = runtime.bridge("r", KEY, jar);
    guest = (request, out, pipe) -> asked.countDown();
    CompletableFuture<Void> call =
        CompletableFuture.runAsync(() -> bridge.resync("r", "{}", "null", "PLAYER"));
    assertThat(asked.await(5, TimeUnit.SECONDS)).isTrue();

    runtime.abort("another");
    runtime.abort("r");

    assertThatThrownBy(call::join).hasCauseInstanceOf(GameCallFailedException.class);
    assertThat(runtime.holds("r")).isFalse();
    assertThat(closed("ROOM_ENDED")).isEqualTo(1);
    assertThat(closed("TIMEOUT")).isZero();
  }

  @Test
  void everyReasonIsCountedFromZeroSoTheFirstOneIsAnIncrease() {
    assertThat(meters.get("turnbase.sandbox.closed").counters()).hasSize(Closed.values().length);
  }

  @Test
  void aGuestThatDoesNotAnswerIsDestroyedAtTheDeadline() {
    guest = (request, out, pipe) -> {};
    assertFailure(GameFailureKind.GAME_FAILURE_KIND_TIMEOUT, "TIMEOUT");
  }

  @Test
  void aSlowGuestIsDestroyedEarlyWhenTooManyOthersAreSlow() {
    restartWith(new CallLimits(Duration.ofSeconds(30), Duration.ofMillis(100), 1));
    GameBridge first = runtime.bridge("first", KEY, jar);
    GameBridge second = runtime.bridge("second", KEY, jar);
    guest = (request, out, pipe) -> {};
    CompletableFuture<String> slow =
        CompletableFuture.supplyAsync(() -> first.processAction("first", "s", "p", "a"));
    org.awaitility.Awaitility.await().until(() -> limits.slowCalls() == 1);

    assertThatExceptionOfType(GameCallFailedException.class)
        .isThrownBy(() -> second.processAction("second", "s", "p", "a"))
        .satisfies(e -> assertThat(e.kind()).isEqualTo(GameFailureKind.GAME_FAILURE_KIND_TIMEOUT));

    assertThat(closed("SLOW_LIMIT")).isEqualTo(1);
    assertThat(slow).isNotDone();
    runtime.abort("first");
    assertThatThrownBy(slow::join).hasCauseInstanceOf(GameCallFailedException.class);
    assertThat(limits.slowCalls()).isZero();
  }

  @Test
  void aGuestThatDiesIsACrash() {
    guest = (request, out, pipe) -> pipe.close();
    assertFailure(GameFailureKind.GAME_FAILURE_KIND_CONTEXT_CRASH, "CRASHED");
  }

  @Test
  void aReplyWithAnImpossibleLengthIsRefusedWithoutReadingIt() {
    guest =
        (request, out, pipe) -> {
          out.writeInt(request.id());
          out.writeByte(0);
          out.writeInt(Integer.MAX_VALUE);
          out.flush();
        };
    assertFailure(GameFailureKind.GAME_FAILURE_KIND_MALFORMED_OUTPUT, "MALFORMED_REPLY");
  }

  @Test
  void aReplyToAnotherRequestIsRefused() {
    guest = (request, out, pipe) -> SandboxWire.writeReply(out, 99, Status.OK, "{}");
    assertFailure(GameFailureKind.GAME_FAILURE_KIND_MALFORMED_OUTPUT, "MALFORMED_REPLY");
  }

  /** The guest is misbehaving only from the call after LOAD on, like a real game. */
  private void assertFailure(GameFailureKind kind, String reason) {
    Guest misbehaving = guest;
    guest = SandboxGameRuntimeTest::echo;
    GameBridge bridge = runtime.bridge("r", KEY, jar);
    guest = misbehaving;

    assertThatExceptionOfType(GameCallFailedException.class)
        .isThrownBy(() -> bridge.processAction("r", "s", "p", "a"))
        .satisfies(e -> assertThat(e.kind()).isEqualTo(kind));

    assertThat(closed(reason)).isEqualTo(1);
    assertThat(runtime.holds("r")).isFalse();
    guest = SandboxGameRuntimeTest::echo;
    assertThat(runtime.bridge("r", KEY, jar)).isNotSameAs(bridge);
  }

  @Test
  void onlyTheCallsThatLoadTheGameMayReportACodeLoadError() {
    GameBridge bridge = runtime.bridge("r", KEY, jar);
    guest =
        (request, out, pipe) ->
            SandboxWire.writeReply(out, request.id(), Status.CODE_LOAD_ERROR, "x".repeat(100_000));

    assertThatExceptionOfType(CodeLoadFailedException.class)
        .isThrownBy(() -> bridge.createSession("r", "Game", "[]", "{}"))
        .satisfies(e -> assertThat(String.valueOf(e.getMessage()).length()).isLessThan(600));
    assertThatExceptionOfType(GameCallFailedException.class)
        .isThrownBy(() -> bridge.processAction("r", "s", "p", "a"))
        .satisfies(
            e ->
                assertThat(e.kind())
                    .isEqualTo(GameFailureKind.GAME_FAILURE_KIND_HANDLER_EXCEPTION));
  }

  @Test
  void anUnexpectedErrorIsAFailedHandler() {
    GameBridge bridge = runtime.bridge("r", KEY, jar);
    guest =
        (request, out, pipe) ->
            SandboxWire.writeReply(out, request.id(), Status.UNEXPECTED_ERROR, "boom");

    assertThatExceptionOfType(GameCallFailedException.class)
        .isThrownBy(() -> bridge.processAction("r", "s", "p", "a"))
        .withMessageContaining("boom");
  }

  @Test
  void anIdleRoomLosesItsSandboxAndGetsANewOneOnItsNextInput() {
    GameBridge before = runtime.bridge("idle", KEY, jar);
    nanos.addAndGet(IDLE.toNanos() - 1);
    runtime.bridge("busy", KEY, jar);
    runtime.evictIdle();
    assertThat(runtime.holds("idle")).isTrue();

    nanos.addAndGet(1);
    runtime.evictIdle();

    assertThat(runtime.holds("idle")).isFalse();
    assertThat(runtime.holds("busy")).isTrue();
    assertThat(closed("IDLE")).isEqualTo(1);
    assertThat(runtime.bridge("idle", KEY, jar)).isNotSameAs(before);
  }

  @Test
  void aPooledSandboxThatDiedWhileWaitingIsReplacedOnce() {
    guest =
        (request, out, pipe) -> {
          if (connections.get() == 1) {
            pipe.close();
          } else {
            echo(request, out, pipe);
          }
        };

    assertThat(runtime.bridge("r", KEY, jar)).isNotNull();
    assertThat(connections).hasValue(2);
  }

  @Test
  void whenNoSandboxStartsTheHostIsUnavailable() throws IOException {
    guest = (request, out, pipe) -> pipe.close();
    assertThatExceptionOfType(GameRuntimeUnavailableException.class)
        .isThrownBy(() -> runtime.bridge("r", KEY, jar));

    server.close();
    assertThatExceptionOfType(GameRuntimeUnavailableException.class)
        .isThrownBy(() -> runtime.bridge("r", KEY, jar));
    assertThat(runtime.holds("r")).isFalse();
  }

  @Test
  void aJarOverTheLimitOrMissingIsNotSent() throws IOException {
    Path big = directory.resolve("big.jar");
    try (var file = new java.io.RandomAccessFile(big.toFile(), "rw")) {
      file.setLength(SandboxWire.MAX_JAR_BYTES + 1L);
    }

    assertThatExceptionOfType(GameRuntimeUnavailableException.class)
        .isThrownBy(() -> runtime.bridge("r", KEY, big));
    assertThatExceptionOfType(GameRuntimeUnavailableException.class)
        .isThrownBy(() -> runtime.bridge("r", KEY, directory.resolve("none.jar")));
    assertThat(connections).hasValue(0);
  }

  /** Whatever comes instead of an id did not come from the launcher. */
  @Test
  void aSandboxWithoutAnIdIsNotUsed() {
    sandboxId = "x".repeat(LauncherStatus.idLength());

    assertThatExceptionOfType(GameRuntimeUnavailableException.class)
        .isThrownBy(() -> runtime.bridge("r", KEY, jar));
    assertThat(runtime.holds("r")).isFalse();
  }

  @Test
  void aDeathTheLauncherReportsIsCountedForTheGame() {
    runtime.bridge("r", KEY, jar);
    status =
        new LauncherStatus(
            List.of(), List.of(new LauncherStatus.Died(sandboxId, "forbidden-syscall", "execve")));

    runtime.watch();

    assertThat(
            meters
                .get("turnbase.sandbox.died")
                .tags("gameId", "game", "gameVersion", "1.0.0", "call", "execve")
                .counter()
                .count())
        .isEqualTo(1);
  }

  @Test
  void stoppingTheHostDestroysEverySandbox() {
    runtime.bridge("a", KEY, jar);
    runtime.bridge("b", KEY, jar);

    runtime.close();

    awaitClosedByHost(2);
    assertThat(closed("HOST_STOPPED")).isEqualTo(2);
  }

  private double closed(String reason) {
    return meters.get("turnbase.sandbox.closed").tag("reason", reason).counter().count();
  }

  private void awaitClosedByHost(int expected) {
    org.awaitility.Awaitility.await().until(() -> closedByHost.get() == expected);
  }

  private void accept() {
    try {
      while (true) {
        SocketChannel pipe = server.accept();
        connections.incrementAndGet();
        Thread.ofVirtual().start(() -> serve(pipe));
      }
    } catch (IOException e) {
      // The test is over.
    }
  }

  private void serve(SocketChannel pipe) {
    try (pipe) {
      DataInputStream in = new DataInputStream(Channels.newInputStream(pipe));
      DataOutputStream out = new DataOutputStream(Channels.newOutputStream(pipe));
      out.writeBytes(sandboxId);
      while (true) {
        Request request = SandboxWire.readRequest(in);
        guest.handle(request, out, pipe);
      }
    } catch (IOException e) {
      closedByHost.incrementAndGet();
    }
  }

  private static void echo(Request request, DataOutputStream out, SocketChannel pipe)
      throws IOException {
    String text = request.op() == Op.LOAD ? "" : request.op() + ":" + request.text(0);
    SandboxWire.writeReply(out, request.id(), Status.OK, text);
  }
}
