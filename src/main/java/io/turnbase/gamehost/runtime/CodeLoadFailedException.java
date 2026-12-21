package io.turnbase.gamehost.runtime;

/** The game's entry class is missing, broken or not a game (FR-LOAD-005). */
public final class CodeLoadFailedException extends RuntimeException {
  private static final long serialVersionUID = 1L;

  public CodeLoadFailedException(String message) {
    super(GameCallFailedException.shorten(message));
  }
}
