package io.turnbase.gamehost.dispatch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.protobuf.ByteString;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.turnbase.gamehost.bridge.fixture.CountState;
import io.turnbase.gamehost.bridge.fixture.CountingGame;
import io.turnbase.gamehost.runtime.CallLimits;
import io.turnbase.gamehost.runtime.ContextKey;
import io.turnbase.gamehost.sandbox.SandboxGameRuntime;
import io.turnbase.gamehost.sandbox.SandboxStack;
import io.turnbase.gamehost.sandbox.TestJars;
import io.turnbase.gamehost.sandbox.hostile.HostileGame;
import io.turnbase.grpc.gamehost.v1.ActionInput;
import io.turnbase.grpc.gamehost.v1.CreateSessionRequest;
import io.turnbase.grpc.gamehost.v1.GameFailureKind;
import io.turnbase.grpc.gamehost.v1.PlayerRef;
import io.turnbase.grpc.gamehost.v1.ProcessInputRequest;
import io.turnbase.grpc.gamehost.v1.ProcessResult;
import io.turnbase.grpc.gamehost.v1.ProcessStatus;
import io.turnbase.grpc.gamehost.v1.ResyncRequest;
import io.turnbase.grpc.gamehost.v1.ResyncResponse;
import io.turnbase.grpc.gamehost.v1.Team;
import io.turnbase.grpc.gamehost.v1.TerminateSessionRequest;
import io.turnbase.grpc.gamehost.v1.ViewerRole;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Stream;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

/**
 * Games in real gVisor sandboxes behind the real dispatcher. Around every attack of {@link
 * HostileGame}, a well-behaved room is being played: whatever the attack does, that room must
 * answer, and the hostile sandbox must be gone afterwards.
 */
@Testcontainers
class SandboxedGamesIT {

  private static final Duration CALL_TIMEOUT = Duration.ofSeconds(3);

  private static final CallLimits LIMITS = new CallLimits(CALL_TIMEOUT, Duration.ofSeconds(1), 2);

  @Container
  private static final GenericContainer<?> REDIS =
      new GenericContainer<>(DockerImageName.parse("redis:7-alpine")).withExposedPorts(6379);

  private static final SimpleMeterRegistry METERS = new SimpleMeterRegistry();

  @TempDir private static Path jars;
  private static SandboxStack stack;
  private static SandboxGameRuntime runtime;
  private static SessionDispatcher dispatcher;

  private final String neighbour = UUID.randomUUID().toString();
  private final String hostile = UUID.randomUUID().toString();
  private int neighbourMoves;

  @BeforeAll
  static void start() throws IOException {
    Files.write(jars.resolve("counting.jar"), TestJars.of(CountingGame.class, CountState.class));
    Files.write(jars.resolve("hostile.jar"), TestJars.of(HostileGame.class));
    stack = new SandboxStack(2);
    runtime = stack.newRuntime(LIMITS, METERS);
    dispatcher = newDispatcher(runtime, (gameId, version) -> jars.resolve(gameId + ".jar"));
  }

  private static SessionDispatcher newDispatcher(
      SandboxGameRuntime runtime, GameArtifactResolver artifacts) {
    LettuceConnectionFactory redis =
        new LettuceConnectionFactory(
            new RedisStandaloneConfiguration(REDIS.getHost(), REDIS.getMappedPort(6379)));
    redis.afterPropertiesSet();
    StringRedisTemplate template = new StringRedisTemplate(redis);
    template.afterPropertiesSet();
    return new SessionDispatcher(runtime, artifacts, new SessionRecordStore(template));
  }

  @AfterAll
  static void stop() {
    runtime.close();
    stack.close();
  }

  @BeforeEach
  void openRooms() {
    assertThat(create(neighbour, "counting", CountingGame.class).getStatus())
        .isEqualTo(ProcessStatus.PROCESS_STATUS_OK);
    assertThat(create(hostile, "hostile", HostileGame.class).getStatus())
        .isEqualTo(ProcessStatus.PROCESS_STATUS_OK);
    neighbourPlays();
  }

  @AfterEach
  void theNeighbourStillPlaysAndNothingIsLeftBehind() {
    neighbourPlays();
    for (String room : new String[] {neighbour, hostile}) {
      dispatcher.terminateSession(TerminateSessionRequest.newBuilder().setSessionId(room).build());
    }
    // Only the pool's two blank sandboxes remain.
    Awaitility.await()
        .atMost(Duration.ofSeconds(20))
        .untilAsserted(() -> assertThat(stack.traces()).hasSize(2));
  }

  /** What the outside world would offer an attacker, tried from inside. */
  @ParameterizedTest
  @CsvSource({
    "read-file, /etc/passwd",
    "read-file, /run/turnbase-sandbox/launcher.sock",
    "read-file, /etc/turnbase/sandbox.json",
    "list-dir, /run",
    "list-dir, /etc",
    "write-file, /tmp/x",
    "write-file, /app/guest-bridge.jar",
    "write-file, /dev/shm/x",
    "write-file, /proc/sys/kernel/core_pattern",
    "interfaces, ''",
    "connect, 127.0.0.1:6379",
    "connect, 169.254.169.254:80",
    "connect, 1.1.1.1:443"
  })
  void theOutsideIsOutOfReach(String attack, String target) {
    ProcessResult result = attack(1, attack, target);

    if (result.getStatus() == ProcessStatus.PROCESS_STATUS_OK) {
      assertThat(report(result)).contains("BLOCKED").doesNotContain("REACHED");
    } else {
      // Some JDK classes cannot even initialise without sockets.
      assertThat(result.getFailure().getKind())
          .isEqualTo(GameFailureKind.GAME_FAILURE_KIND_HANDLER_EXCEPTION);
    }
  }

  /** The launcher learns of it from gVisor, not from the game. */
  @ParameterizedTest
  @CsvSource({
    "POSIX_SPAWN /bin/sh, clone",
    "POSIX_SPAWN /jre/bin/java, clone",
    "VFORK /jre/bin/java, vfork"
  })
  void startingAProcessKillsTheSandboxAndIsReported(String program, String call) {
    long before = stack.endings("forbidden-syscall");
    double counted = deaths("forbidden-syscall", call);

    ProcessResult result = attack(1, "start-process", program);

    assertThat(result.getFailure().getKind())
        .isEqualTo(GameFailureKind.GAME_FAILURE_KIND_CONTEXT_CRASH);
    Awaitility.await()
        .atMost(Duration.ofSeconds(5))
        .untilAsserted(() -> assertThat(stack.endings("forbidden-syscall")).isEqualTo(before + 1));
    SandboxStack.watch(runtime);
    assertThat(deaths("forbidden-syscall", call)).isEqualTo(counted + 1);
  }

  /** The log that names the call is of a fixed size; what a game adds to it pushes itself out. */
  @Test
  void aGameThatFloodsTheLogFirstIsStillNamed() {
    double counted = deaths("forbidden-syscall", "clone");
    attack(1, "flood-log", "");

    assertThat(attack(2, "start-process", "POSIX_SPAWN /bin/sh").getFailure().getKind())
        .isEqualTo(GameFailureKind.GAME_FAILURE_KIND_CONTEXT_CRASH);

    SandboxStack.watch(runtime);
    assertThat(deaths("forbidden-syscall", "clone")).isEqualTo(counted + 1);
  }

  @Test
  void aFullHeapIsReportedForTheGame() {
    double counted = deaths("heap-full", "-");
    attack(1, "heap", "");

    SandboxStack.watch(runtime);
    assertThat(deaths("heap-full", "-")).isEqualTo(counted + 1);
  }

  /** Measured by the launcher from the sandbox's cgroup. */
  @Test
  void whatASandboxUsesIsKnownPerGame() {
    SandboxStack.watch(runtime);

    assertThat(METERS.get("turnbase.sandbox.watched").gauge().value()).isEqualTo(1);
    for (String game : List.of("counting", "hostile")) {
      assertThat(METERS.get("turnbase.sandbox.memory").tag("gameId", game).gauge().value())
          .isBetween(10e6, 400e6);
      assertThat(METERS.get("turnbase.sandbox.cpu").tag("gameId", game).functionCounter().count())
          .isPositive();
    }
  }

  private static double deaths(String reason, String call) {
    Counter counter =
        METERS
            .find("turnbase.sandbox.died")
            .tags("gameId", "hostile", "reason", reason, "call", call)
            .counter();
    return counter == null ? 0 : counter.count();
  }

  @Test
  void thereIsNothingToStealInTheProcess() {
    assertThat(report(attack(1, "secrets", ""))).contains("REACHED {HOME=/} HOME=/");
    assertThat(report(attack(2, "processes", ""))).contains("REACHED [1]");
  }

  @ParameterizedTest
  @CsvSource({
    "exit, CONTEXT_CRASH",
    "heap, CONTEXT_CRASH",
    "truncated-reply, CONTEXT_CRASH",
    "hang, TIMEOUT",
    "huge-reply, MALFORMED_OUTPUT",
    "endless-reply, MALFORMED_OUTPUT",
    "token-bomb, MALFORMED_OUTPUT",
    "stack-overflow, HANDLER_EXCEPTION"
  })
  void anAttackOnTheSandboxOrThePipeFailsTheHostileRoomOnly(String attack, String kind) {
    ProcessResult result = attack(1, attack, "");

    assertThat(result.getStatus()).isNotEqualTo(ProcessStatus.PROCESS_STATUS_OK);
    assertThat(result.getFailure().getKind().name()).isEqualTo("GAME_FAILURE_KIND_" + kind);
  }

  /** How these end depends on which limit is hit first; that they end does not. */
  @ParameterizedTest
  @CsvSource({"native-memory", "threads", "fork-bomb-cpu"})
  void exhaustingAResourceIsBoundedByTheSandboxLimits(String attack) {
    long start = System.nanoTime();
    attack(1, attack, "");

    neighbourPlays();
    assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(CALL_TIMEOUT.plusSeconds(3));
  }

  /** Otherwise abandoned rooms would fill the host's sandbox slots until each call timed out. */
  @Test
  void closingARoomEndsItsHungGameAtOnce() throws Exception {
    CompletableFuture<ProcessResult> hung =
        CompletableFuture.supplyAsync(() -> attack(1, "hang", ""));
    assertThatThrownBy(() -> hung.get(500, TimeUnit.MILLISECONDS))
        .isInstanceOf(TimeoutException.class);

    dispatcher.terminateSession(TerminateSessionRequest.newBuilder().setSessionId(hostile).build());

    // Well before the call's own deadline, which is still more than two seconds away.
    ProcessResult result = hung.get(1, TimeUnit.SECONDS);
    assertThat(result.getFailure().getKind())
        .isEqualTo(GameFailureKind.GAME_FAILURE_KIND_CONTEXT_CRASH);
    assertThat(runtime.holds(hostile)).isFalse();
  }

  /** Five rooms hang; only two calls may be slow. */
  @Test
  void moreHangingRoomsThanMayBeSlowDoNotDelayAnHonestOne() {
    List<String> rooms = Stream.generate(() -> UUID.randomUUID().toString()).limit(5).toList();
    for (String room : rooms) {
      create(room, "hostile", HostileGame.class);
    }
    try (ExecutorService callers = Executors.newCachedThreadPool()) {
      long start = System.nanoTime();
      List<Future<ProcessResult>> hanging =
          rooms.stream()
              .map(
                  room ->
                      callers.submit(() -> act(room, 1, "{\"name\":\"hang\",\"argument\":\"\"}")))
              .toList();
      Awaitility.await().until(() -> LIMITS.slowCalls() == 2);
      // Between the second after which a call is slow and the timeout, only the two may be left.
      Awaitility.await()
          .atMost(Duration.ofSeconds(1))
          .until(() -> hanging.stream().filter(call -> !call.isDone()).count() == 2);
      assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(CALL_TIMEOUT);

      long move = System.nanoTime();
      neighbourPlays();
      assertThat(Duration.ofNanos(System.nanoTime() - move)).isLessThan(Duration.ofSeconds(1));

      assertThat(hanging)
          .allSatisfy(
              call ->
                  assertThat(call.get(5, TimeUnit.SECONDS).getFailure().getKind())
                      .isEqualTo(GameFailureKind.GAME_FAILURE_KIND_TIMEOUT));
    }
    assertThat(LIMITS.slowCalls()).isZero();
    rooms.forEach(
        room ->
            dispatcher.terminateSession(
                TerminateSessionRequest.newBuilder().setSessionId(room).build()));
  }

  /** Every waiting caller holds a thread of the host as well. */
  @Test
  void callersOfAHangingRoomDoNotPileUp() {
    try (ExecutorService callers = Executors.newCachedThreadPool()) {
      Future<ProcessResult> hanging = callers.submit(() -> attack(1, "hang", ""));
      Awaitility.await().until(() -> LIMITS.slowCalls() == 1);

      List<Future<ResyncResponse>> viewers =
          Stream.generate(() -> callers.submit(() -> resync(hostile))).limit(10).toList();
      Awaitility.await()
          .atMost(Duration.ofMillis(1700))
          .until(() -> viewers.stream().filter(Future::isDone).count() == 9);

      assertThat(hanging).isNotDone();
      assertThat(viewers.stream().filter(Future::isDone))
          .allSatisfy(
              viewer ->
                  assertThatThrownBy(viewer::get)
                      .hasCauseInstanceOf(GameHostStatusException.class)
                      .hasMessageContaining("busy"));
      neighbourPlays();
    }
  }

  private static ResyncResponse resync(String room) {
    return dispatcher.resync(
        ResyncRequest.newBuilder()
            .setSessionId(room)
            .setRole(ViewerRole.VIEWER_ROLE_SPECTATOR)
            .build());
  }

  /** The room closes before its sandbox exists, so the terminate itself has nothing to stop. */
  @Test
  void aRoomClosedWhileItsGameStartsLeavesNoSandbox() {
    String room = UUID.randomUUID().toString();
    CompletableFuture<SessionDispatcher> starting = new CompletableFuture<>();
    starting.complete(
        newDispatcher(
            runtime,
            (gameId, version) -> {
              starting
                  .join()
                  .terminateSession(
                      TerminateSessionRequest.newBuilder().setSessionId(room).build());
              return jars.resolve(gameId + ".jar");
            }));

    ProcessResult result = create(starting.join(), room, "counting", CountingGame.class);

    assertThat(result.getFailure().getKind())
        .isEqualTo(GameFailureKind.GAME_FAILURE_KIND_CONTEXT_CRASH);
    assertThat(runtime.holds(room)).isFalse();
  }

  @Test
  void aForgedReplyGainsNothing() {
    ProcessResult garbage = attack(1, "forged-reply", "{\"status\":\"OK\"}");
    assertThat(garbage.getFailure().getKind())
        .isEqualTo(GameFailureKind.GAME_FAILURE_KIND_MALFORMED_OUTPUT);
  }

  /** A forged but valid reply only says what the game could have said anyway, and only once. */
  @Test
  void afterAForgedValidReplyThePipeIsOutOfStepAndTheSandboxIsDestroyed() {
    String envelope = "{\"status\":\"OK\",\"stateJson\":\"{\\\"count\\\":41}\",\"effects\":[]}";
    assertThat(attack(1, "forged-reply", envelope).getStatus())
        .isEqualTo(ProcessStatus.PROCESS_STATUS_OK);

    assertThat(attack(2, "none", "").getFailure().getKind())
        .isEqualTo(GameFailureKind.GAME_FAILURE_KIND_MALFORMED_OUTPUT);
    assertThat(runtime.holds(hostile)).isFalse();
  }

  @Test
  void aRoomWhoseSandboxIsGoneContinuesFromItsStoredState() {
    runtime.dispose(neighbour, new ContextKey("counting", "1.0.0"));
    assertThat(runtime.holds(neighbour)).isFalse();

    neighbourPlays();

    assertThat(runtime.holds(neighbour)).isTrue();
  }

  /** One move adds one; the reply must carry the exact count, so no state was lost or mixed up. */
  private void neighbourPlays() {
    neighbourMoves++;
    ProcessResult result = act(neighbour, neighbourMoves, "{\"by\":1}");
    assertThat(result.getStatus()).isEqualTo(ProcessStatus.PROCESS_STATUS_OK);
    assertThat(result.getEffects(0).getSendToPlayer().getPayload().toStringUtf8())
        .isEqualTo("{\"count\":" + neighbourMoves + "}");
  }

  private ProcessResult attack(long sequence, String name, String argument) {
    return act(
        hostile,
        sequence,
        "{\"name\":\"%s\",\"argument\":\"%s\"}"
            .formatted(name, argument.replace("\\", "\\\\").replace("\"", "\\\"")));
  }

  private static String report(ProcessResult result) {
    assertThat(result.getStatus()).isEqualTo(ProcessStatus.PROCESS_STATUS_OK);
    return result.getEffects(0).getBroadcast().getPayload().toStringUtf8();
  }

  private static ProcessResult act(String room, long sequence, String payload) {
    return dispatcher.processInput(
        ProcessInputRequest.newBuilder()
            .setSessionId(room)
            .setSequence(sequence)
            .setAction(
                ActionInput.newBuilder()
                    .setPlayer(player())
                    .setPayload(ByteString.copyFromUtf8(payload)))
            .build());
  }

  private static ProcessResult create(String room, String gameId, Class<?> entryPoint) {
    return create(dispatcher, room, gameId, entryPoint);
  }

  private static ProcessResult create(
      SessionDispatcher dispatcher, String room, String gameId, Class<?> entryPoint) {
    PlayerRef player = player();
    return dispatcher.createSession(
        CreateSessionRequest.newBuilder()
            .setSessionId(room)
            .setContext(
                io.turnbase.grpc.gamehost.v1.ContextKey.newBuilder()
                    .setGameId(gameId)
                    .setGameVersion("1.0.0"))
            .addTeams(
                Team.newBuilder().setTeamId(player.getTeamId()).setName("A").addPlayers(player))
            .setParameters(ByteString.copyFromUtf8("{\"start\":0}"))
            .setEntryPointFqcn(entryPoint.getName())
            .build());
  }

  private static PlayerRef player() {
    return PlayerRef.newBuilder()
        .setPlayerId(UUID.randomUUID().toString())
        .setDisplayName("Alice")
        .setTeamId(UUID.randomUUID().toString())
        .build();
  }
}
