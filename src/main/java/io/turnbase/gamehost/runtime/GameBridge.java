package io.turnbase.gamehost.runtime;

/**
 * The guest boundary (game-host-internals.md §3.3): strings in, one JSON envelope out. The returned
 * text is written by game code and is untrusted.
 */
public interface GameBridge {

  String createSession(
      String sessionId, String entryPointFqcn, String teamsJson, String parametersJson);

  /** Crash recovery (§9.3): builds the game instance without running {@code onInit}. */
  void restoreSession(String sessionId, String entryPointFqcn);

  String processAction(String sessionId, String stateJson, String playerJson, String payloadJson);

  String processPlayerJoined(String sessionId, String stateJson, String playerJson);

  String processPlayerLeft(String sessionId, String stateJson, String playerJson, String reason);

  String resync(String sessionId, String stateJson, String viewerJson, String role);
}
