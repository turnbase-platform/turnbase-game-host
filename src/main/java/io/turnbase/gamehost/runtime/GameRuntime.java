package io.turnbase.gamehost.runtime;

import io.turnbase.gamehost.espresso.ContextKey;
import java.nio.file.Path;
import java.util.Optional;
import java.util.Set;

/** Executes games. Calls for one session are serialized by the dispatcher's session lock. */
public interface GameRuntime {

  /**
   * The bridge that serves this session, started if it is not running.
   *
   * @throws GameRuntimeUnavailableException if this host cannot run a game now; never the game's
   *     fault
   */
  GameBridge bridge(String sessionId, ContextKey key, Path artifact);

  /**
   * Whether the guest still has the session's game instance. When it does not, the dispatcher
   * restores the session from its record before the next call.
   */
  boolean holds(String sessionId);

  void sessionStarted(String sessionId, ContextKey key);

  void sessionEnded(String sessionId, ContextKey key);

  /** Drops the session's game instance. Safe to call for a session that has none. */
  void dispose(String sessionId, ContextKey key);

  /**
   * The session is over: stops a call in progress, if this runtime can, so a game that hangs does
   * not outlive its room. Never blocks and is safe for a session that has no game instance; {@link
   * #dispose} still follows for one that has.
   */
  void abort(String sessionId);

  /**
   * What the dispatcher holds callers to that wait for a room whose game is still busy. Empty: they
   * wait as long as it takes.
   */
  default Optional<CallLimits> callLimits() {
    return Optional.empty();
  }

  /** The game versions this host is currently serving, for {@code ReportContexts}. */
  Set<ContextKey> liveContextKeys();

  int activeSessionCount();
}
