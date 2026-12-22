package io.turnbase.gamehost.dispatch;

import static net.logstash.logback.argument.StructuredArguments.kv;

import com.google.protobuf.ByteString;
import io.grpc.Status;
import io.turnbase.gamehost.runtime.CallLimits;
import io.turnbase.gamehost.runtime.CodeLoadFailedException;
import io.turnbase.gamehost.runtime.ContextKey;
import io.turnbase.gamehost.runtime.GameBridge;
import io.turnbase.gamehost.runtime.GameCallFailedException;
import io.turnbase.gamehost.runtime.GameRuntime;
import io.turnbase.gamehost.runtime.GameRuntimeUnavailableException;
import io.turnbase.grpc.gamehost.v1.CreateSessionRequest;
import io.turnbase.grpc.gamehost.v1.GameFailure;
import io.turnbase.grpc.gamehost.v1.GameFailureKind;
import io.turnbase.grpc.gamehost.v1.PlayerLeftReason;
import io.turnbase.grpc.gamehost.v1.ProcessInputRequest;
import io.turnbase.grpc.gamehost.v1.ProcessResult;
import io.turnbase.grpc.gamehost.v1.ProcessStatus;
import io.turnbase.grpc.gamehost.v1.ResyncRequest;
import io.turnbase.grpc.gamehost.v1.ResyncResponse;
import io.turnbase.grpc.gamehost.v1.TerminateSessionRequest;
import io.turnbase.grpc.gamehost.v1.TerminateSessionResponse;
import io.turnbase.grpc.gamehost.v1.ViewerRole;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Dispatches the four {@code GameHostService} RPCs against the context/bridge/Redis machinery
 * (game-host-internals.md §9.1). Per-session single-flight locking (FR-SESS-006) serializes inputs
 * for one session; different sessions run concurrently.
 */
public final class SessionDispatcher {

  private static final Logger log = LoggerFactory.getLogger(SessionDispatcher.class);

  private final GameRuntime runtime;
  private final GameArtifactResolver artifactResolver;
  private final SessionRecordStore recordStore;

  /**
   * This host's view of which sessions it has bound locally — absent here means recovery (§9.3).
   */
  private final Map<String, ContextKey> localSessions = new ConcurrentHashMap<>();

  /**
   * Per-session single-flight locks. An entry exists only while a call holds or waits for it
   * ({@link SessionLock#users}), so the map is empty when the host is idle.
   */
  private final Map<String, SessionLock> locks = new ConcurrentHashMap<>();

  /**
   * Terminated sessions whose guest instance is still to be disposed because a handler held the
   * session lock when {@code TerminateSession} arrived (§9.1). Drained by whoever releases the
   * lock.
   */
  private final Map<String, ContextKey> pendingDispose = new ConcurrentHashMap<>();

  /**
   * Sessions terminated on this host — a late input is rejected and a discarded in-flight result
   * must never resurrect Redis. Bounded and expiring, see {@link TerminatedSessions}.
   */
  private final TerminatedSessions terminated;

  /** A session lock and the number of calls currently holding or waiting for it. */
  private static final class SessionLock {
    final ReentrantLock lock = new ReentrantLock();

    /** Only read and written inside {@code locks.compute}. */
    int users;

    /** One slow waiter per room, or a single room could take every place for slow calls. */
    final AtomicBoolean slowWaiter = new AtomicBoolean();
  }

  public SessionDispatcher(
      GameRuntime runtime, GameArtifactResolver artifactResolver, SessionRecordStore recordStore) {
    this(runtime, artifactResolver, recordStore, new TerminatedSessions());
  }

  SessionDispatcher(
      GameRuntime runtime,
      GameArtifactResolver artifactResolver,
      SessionRecordStore recordStore,
      TerminatedSessions terminated) {
    this.runtime = runtime;
    this.artifactResolver = artifactResolver;
    this.recordStore = recordStore;
    this.terminated = terminated;
  }

  /** Sizes of the per-session structures, for tests that assert nothing is retained. */
  int trackedSessionCount() {
    return localSessions.size() + locks.size() + pendingDispose.size();
  }

  public ProcessResult createSession(CreateSessionRequest request) {
    String sessionId = request.getSessionId();
    return withLock(
        sessionId,
        () -> {
          Optional<SessionRecord> existing = recordStore.find(sessionId);
          if (existing.isPresent()) {
            return replay(sessionId, 0, existing.get(), true);
          }

          ContextKey key =
              new ContextKey(
                  request.getContext().getGameId(), request.getContext().getGameVersion());
          GameBridge bridge = resolve(sessionId, key);
          String teamsJson = TeamsJson.encode(request.getTeamsList());
          String parametersJson = request.getParameters().toStringUtf8();

          EnvelopeCodec.ParsedInvocation parsed;
          try {
            parsed =
                EnvelopeCodec.invocation(
                    () ->
                        bridge.createSession(
                            sessionId, request.getEntryPointFqcn(), teamsJson, parametersJson));
          } catch (CodeLoadFailedException e) {
            disposeGuestSession(sessionId, key);
            throw new GameHostStatusException(
                Status.FAILED_PRECONDITION
                    .withDescription("code load failed: " + e.getMessage())
                    .withCause(e));
          }

          if (!parsed.ok()) {
            disposeGuestSession(sessionId, key);
            GameFailure failure = Objects.requireNonNull(parsed.failure());
            return ProcessResult.newBuilder()
                .setSessionId(sessionId)
                .setSequence(0)
                .setStatus(ProcessStatus.PROCESS_STATUS_FAILED)
                .setFailure(failure)
                .build();
          }

          bindLocally(sessionId, key);
          log.info(
              "Session created {} {} {}",
              kv("sessionId", sessionId),
              kv("gameId", key.gameId()),
              kv("gameVersion", key.version()));
          recordStore.save(
              sessionId,
              new SessionRecord(
                  key,
                  request.getEntryPointFqcn(),
                  parsed.stateJson(),
                  0,
                  SessionRecord.Outcome.OK,
                  parsed.effectsRawJson(),
                  null,
                  null,
                  List.of()));

          return ProcessResult.newBuilder()
              .setSessionId(sessionId)
              .setSequence(0)
              .setStatus(ProcessStatus.PROCESS_STATUS_OK)
              .addAllEffects(parsed.effects())
              .build();
        });
  }

  public ProcessResult processInput(ProcessInputRequest request) {
    String sessionId = request.getSessionId();
    long sequence = request.getSequence();
    return withLock(
        sessionId,
        () -> {
          rejectIfTerminated(sessionId);
          SessionRecord record =
              recordStore
                  .find(sessionId)
                  .orElseThrow(
                      () ->
                          new GameHostStatusException(
                              Status.NOT_FOUND.withDescription("no session record: " + sessionId)));

          if (record.skippedSequences().contains(sequence)) {
            throw new GameHostStatusException(
                Status.OUT_OF_RANGE.withDescription(
                    "sequence %d was never applied and a later one was: %s"
                        .formatted(sequence, sessionId)));
          }
          if (sequence <= record.lastAppliedSequence()) {
            return replay(sessionId, sequence, record, false);
          }

          EnvelopeCodec.ParsedInvocation parsed =
              EnvelopeCodec.invocation(
                  () -> invoke(recover(sessionId, record), request, record.stateJson()));

          SessionRecord updated;
          ProcessResult.Builder result =
              ProcessResult.newBuilder().setSessionId(sessionId).setSequence(sequence);
          if (parsed.ok()) {
            updated =
                new SessionRecord(
                    record.contextKey(),
                    record.entryPointFqcn(),
                    parsed.stateJson(),
                    sequence,
                    SessionRecord.Outcome.OK,
                    parsed.effectsRawJson(),
                    null,
                    null,
                    record.skippedAfter(sequence));
            result.setStatus(ProcessStatus.PROCESS_STATUS_OK).addAllEffects(parsed.effects());
          } else {
            GameFailure failure = Objects.requireNonNull(parsed.failure());
            updated =
                new SessionRecord(
                    record.contextKey(),
                    record.entryPointFqcn(),
                    record.stateJson(),
                    sequence,
                    SessionRecord.Outcome.FAILED,
                    "[]",
                    failure.getKind().name(),
                    failure.getMessage(),
                    record.skippedAfter(sequence));
            result.setStatus(ProcessStatus.PROCESS_STATUS_FAILED).setFailure(failure);
          }

          if (!terminated.contains(sessionId)) {
            recordStore.save(sessionId, updated);
          }
          return result.build();
        });
  }

  public ResyncResponse resync(ResyncRequest request) {
    String sessionId = request.getSessionId();
    return withLock(
        sessionId,
        () -> {
          rejectIfTerminated(sessionId);
          SessionRecord record =
              recordStore
                  .find(sessionId)
                  .orElseThrow(
                      () ->
                          new GameHostStatusException(
                              Status.NOT_FOUND.withDescription("no session record: " + sessionId)));

          String viewerJson = request.hasViewer() ? TeamsJson.encode(request.getViewer()) : "null";
          String role =
              request.getRole() == ViewerRole.VIEWER_ROLE_SPECTATOR ? "SPECTATOR" : "PLAYER";

          EnvelopeCodec.ParsedView parsed =
              EnvelopeCodec.view(
                  () ->
                      recover(sessionId, record)
                          .resync(sessionId, record.stateJson(), viewerJson, role));

          ResyncResponse.Builder response =
              ResyncResponse.newBuilder()
                  .setSessionId(sessionId)
                  .setAsOfSequence(record.lastAppliedSequence());
          if (parsed.ok()) {
            response
                .setStatus(ProcessStatus.PROCESS_STATUS_OK)
                .setView(ByteString.copyFromUtf8(parsed.viewJson()));
          } else {
            response
                .setStatus(ProcessStatus.PROCESS_STATUS_FAILED)
                .setFailure(Objects.requireNonNull(parsed.failure()));
          }
          return response.build();
        });
  }

  /**
   * Non-blocking and idempotent (§9.1): never waits on the per-session lock. Deletes the Redis
   * record and returns immediately; an in-flight handler's result, once its lock frees, is
   * discarded rather than persisted (see the {@code terminated} guard in {@link #processInput}),
   * and the guest instance is disposed at that point rather than here.
   */
  public TerminateSessionResponse terminateSession(TerminateSessionRequest request) {
    String sessionId = request.getSessionId();
    terminated.add(sessionId);
    runtime.abort(sessionId);
    recordStore.delete(sessionId);
    releaseLocally(sessionId);
    log.info("Session terminated {}", kv("sessionId", sessionId));
    return TerminateSessionResponse.newBuilder().setSessionId(sessionId).build();
  }

  private GameBridge resolve(String sessionId, ContextKey key) {
    Path artifactPath = artifactResolver.resolve(key.gameId(), key.version());
    try {
      GameBridge bridge = runtime.bridge(sessionId, key, artifactPath);
      if (terminated.contains(sessionId)) {
        // Terminated while the game was starting, too early for that abort to find it.
        runtime.abort(sessionId);
      }
      return bridge;
    } catch (GameRuntimeUnavailableException e) {
      throw new GameHostStatusException(
          Status.UNAVAILABLE.withDescription(e.getMessage()).withCause(e));
    }
  }

  /**
   * §9.3 crash recovery: rebuilds the game instance of a session that this host has not seen or
   * whose guest is gone, and binds it.
   */
  private GameBridge recover(String sessionId, SessionRecord record) {
    ContextKey key = record.contextKey();
    boolean needsRestore = !localSessions.containsKey(sessionId) || !runtime.holds(sessionId);
    GameBridge bridge = resolve(sessionId, key);
    if (needsRestore) {
      try {
        bridge.restoreSession(sessionId, record.entryPointFqcn());
      } catch (CodeLoadFailedException e) {
        disposeGuestSession(sessionId, key);
        throw new GameCallFailedException(
            GameFailureKind.GAME_FAILURE_KIND_CODE_LOAD_ERROR, String.valueOf(e.getMessage()));
      } catch (RuntimeException e) {
        // Without its game instance the guest must not be mistaken for one that holds the session.
        disposeGuestSession(sessionId, key);
        throw e;
      }
      bindLocally(sessionId, key);
    }
    return bridge;
  }

  private void bindLocally(String sessionId, ContextKey key) {
    if (localSessions.putIfAbsent(sessionId, key) == null) {
      runtime.sessionStarted(sessionId, key);
    }
    // A terminate that ran between the caller's checks and the line above found nothing to release
    // and will not run again; release here so the binding and the guest instance are not leaked.
    if (terminated.contains(sessionId)) {
      releaseLocally(sessionId);
    }
  }

  /**
   * Drops this host's binding and disposes the guest instance (§6.2), as soon as no handler holds
   * the session lock. Whichever of the two paths finds the binding removes it, so the context's
   * active-session count drops exactly once.
   */
  private void releaseLocally(String sessionId) {
    ContextKey key = localSessions.remove(sessionId);
    if (key == null) {
      return;
    }
    runtime.sessionEnded(sessionId, key);
    pendingDispose.put(sessionId, key);
    disposePending(sessionId);
  }

  /**
   * Runs the guest disposal queued by {@link #releaseLocally} if the lock is free. When a handler
   * holds it, that handler's own release calls this again: it queued first and released later.
   */
  private void disposePending(String sessionId) {
    if (!pendingDispose.containsKey(sessionId)) {
      return;
    }
    SessionLock lock = acquire(sessionId, false);
    if (lock == null) {
      return;
    }
    try {
      ContextKey key = pendingDispose.remove(sessionId);
      if (key != null) {
        disposeGuestSession(sessionId, key);
      }
    } finally {
      release(sessionId, lock);
    }
  }

  private void disposeGuestSession(String sessionId, ContextKey key) {
    try {
      runtime.dispose(sessionId, key);
    } catch (RuntimeException e) {
      // The context may have crashed or been closed, which took the guest instance with it.
      log.warn(
          "Guest session not disposed {} {}",
          kv("sessionId", sessionId),
          kv("error", e.toString()));
    }
  }

  private void rejectIfTerminated(String sessionId) {
    if (terminated.contains(sessionId)) {
      throw new GameHostStatusException(
          Status.NOT_FOUND.withDescription("session terminated: " + sessionId));
    }
  }

  private static String invoke(GameBridge client, ProcessInputRequest request, String stateJson) {
    return switch (request.getInputCase()) {
      case ACTION ->
          client.processAction(
              request.getSessionId(),
              stateJson,
              TeamsJson.encode(request.getAction().getPlayer()),
              request.getAction().getPayload().toStringUtf8());
      case PLAYER_JOINED ->
          client.processPlayerJoined(
              request.getSessionId(),
              stateJson,
              TeamsJson.encode(request.getPlayerJoined().getPlayer()));
      case PLAYER_LEFT ->
          client.processPlayerLeft(
              request.getSessionId(),
              stateJson,
              TeamsJson.encode(request.getPlayerLeft().getPlayer()),
              playerLeftReason(request.getPlayerLeft().getReason()));
      case INPUT_NOT_SET ->
          throw new GameHostStatusException(
              Status.INVALID_ARGUMENT.withDescription("ProcessInputRequest has no input set"));
    };
  }

  private static String playerLeftReason(PlayerLeftReason reason) {
    return switch (reason) {
      case PLAYER_LEFT_REASON_GRACE_PERIOD_EXPIRED -> "GRACE_PERIOD_EXPIRED";
      case PLAYER_LEFT_REASON_KICKED -> "KICKED";
      case PLAYER_LEFT_REASON_LEFT -> "LEFT";
      case PLAYER_LEFT_REASON_UNSPECIFIED, UNRECOGNIZED ->
          throw new GameHostStatusException(
              Status.INVALID_ARGUMENT.withDescription("PlayerLeftInput.reason is unspecified"));
    };
  }

  /**
   * CreateSession replays unconditionally as OK per §9.1; ProcessInput replays the recorded
   * outcome.
   */
  private static ProcessResult replay(
      String sessionId, long sequence, SessionRecord record, boolean forceOk) {
    ProcessResult.Builder result =
        ProcessResult.newBuilder().setSessionId(sessionId).setSequence(sequence);
    if (forceOk || record.lastOutcome() == SessionRecord.Outcome.OK) {
      result
          .setStatus(ProcessStatus.PROCESS_STATUS_OK)
          .addAllEffects(EnvelopeCodec.decodeEffectsArray(record.lastEffectsJson()));
    } else {
      result
          .setStatus(ProcessStatus.PROCESS_STATUS_FAILED)
          .setFailure(
              EnvelopeCodec.failure(
                  Objects.requireNonNull(record.lastFailureKind()),
                  Objects.requireNonNull(record.lastFailureMessage())));
    }
    return result.build();
  }

  private <T> T withLock(String sessionId, Supplier<T> action) {
    SessionLock held = Objects.requireNonNull(acquire(sessionId, true));
    try {
      return action.get();
    } finally {
      release(sessionId, held);
      disposePending(sessionId);
    }
  }

  /**
   * Takes the session's lock, creating it on first use. Returns {@code null} only when {@code
   * block} is false and another thread holds it.
   *
   * @throws GameHostStatusException {@code ABORTED} if the room stayed busy for too long
   */
  private @Nullable SessionLock acquire(String sessionId, boolean block) {
    SessionLock session =
        locks.compute(
            sessionId,
            (id, existing) -> {
              SessionLock lock = existing != null ? existing : new SessionLock();
              lock.users++;
              return lock;
            });
    if (block) {
      if (awaitLock(session)) {
        return session;
      }
      forget(sessionId);
      throw new GameHostStatusException(
          Status.ABORTED.withDescription("the room is busy with an earlier call: " + sessionId));
    }
    if (session.lock.tryLock()) {
      return session;
    }
    forget(sessionId);
    return null;
  }

  /** A caller waiting for a slow game holds a thread too, so it is under the same limits. */
  private boolean awaitLock(SessionLock session) {
    CallLimits limits = runtime.callLimits().orElse(null);
    if (limits == null) {
      session.lock.lock();
      return true;
    }
    try {
      return session.lock.tryLock(limits.slowAfter().toNanos(), TimeUnit.NANOSECONDS)
          || awaitSlowLock(session, limits);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return false;
    }
  }

  private static boolean awaitSlowLock(SessionLock session, CallLimits limits)
      throws InterruptedException {
    if (!session.slowWaiter.compareAndSet(false, true)) {
      return false;
    }
    try (CallLimits.Call wait = limits.begin()) {
      return wait.mayGoOn()
          && session.lock.tryLock(limits.timeout().toNanos(), TimeUnit.NANOSECONDS);
    } finally {
      session.slowWaiter.set(false);
    }
  }

  private void release(String sessionId, SessionLock held) {
    held.lock.unlock();
    forget(sessionId);
  }

  /** Drops one user of the lock and the map entry with the last one. */
  private void forget(String sessionId) {
    locks.compute(sessionId, (id, lock) -> lock != null && --lock.users > 0 ? lock : null);
  }
}
