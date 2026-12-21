package io.turnbase.gamehost.runtime;

import org.jspecify.annotations.Nullable;

/** This host cannot start a game now: an infrastructure problem, reported as UNAVAILABLE. */
public final class GameRuntimeUnavailableException extends RuntimeException {
  private static final long serialVersionUID = 1L;

  public GameRuntimeUnavailableException(String message, @Nullable Throwable cause) {
    super(message, cause);
  }
}
