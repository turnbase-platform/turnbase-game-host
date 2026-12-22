package io.turnbase.gamehost.espresso;

import io.turnbase.gamehost.runtime.GameBridge;
import io.turnbase.gamehost.runtime.GameRuntime;
import io.turnbase.gamehost.runtime.GameRuntimeUnavailableException;
import java.nio.file.Path;
import java.util.Set;

/** One Espresso context per game version, shared by its sessions (ADR-0006). */
public final class EspressoGameRuntime implements GameRuntime {

  private final GameContextManager contextManager;

  public EspressoGameRuntime(GameContextManager contextManager) {
    this.contextManager = contextManager;
  }

  @Override
  public GameBridge bridge(String sessionId, ContextKey key, Path artifact) {
    try {
      return contextManager.getOrCreate(key, artifact).bridgeClient();
    } catch (ContextBudgetExhaustedException e) {
      throw new GameRuntimeUnavailableException(String.valueOf(e.getMessage()), e);
    }
  }

  /** A context with active sessions is never evicted, so a session bound here is still there. */
  @Override
  public boolean holds(String sessionId) {
    return true;
  }

  @Override
  public void sessionStarted(String sessionId, ContextKey key) {
    contextManager.sessionStarted(key);
  }

  @Override
  public void sessionEnded(String sessionId, ContextKey key) {
    contextManager.sessionEnded(key);
  }

  @Override
  public void dispose(String sessionId, ContextKey key) {
    contextManager.find(key).ifPresent(context -> context.bridgeClient().disposeSession(sessionId));
  }

  /** Nothing to do: the context is shared by the version's rooms, so a call cannot be cut off. */
  @Override
  public void abort(String sessionId) {}

  @Override
  public Set<ContextKey> liveContextKeys() {
    return contextManager.liveContextKeys();
  }

  @Override
  public int activeSessionCount() {
    return contextManager.activeSessionCount();
  }
}
