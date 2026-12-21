package io.turnbase.gamehost.runtime;

import io.turnbase.grpc.gamehost.v1.GameFailureKind;

/**
 * A call into a game ended without a usable reply. Reported in band as the {@code GameFailure} it
 * carries (game-host-internals.md §12).
 */
public final class GameCallFailedException extends RuntimeException {
  private static final long serialVersionUID = 1L;

  /** The text can come from the game: long enough to diagnose, too short to flood a log. */
  private static final int MAX_MESSAGE = 500;

  private final GameFailureKind kind;

  public GameCallFailedException(GameFailureKind kind, String message) {
    super(shorten(message));
    this.kind = kind;
  }

  public GameFailureKind kind() {
    return kind;
  }

  public static String shorten(String text) {
    return text.length() <= MAX_MESSAGE ? text : text.substring(0, MAX_MESSAGE) + "…";
  }

  public String description() {
    return String.valueOf(getMessage());
  }
}
