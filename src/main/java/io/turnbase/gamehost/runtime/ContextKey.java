package io.turnbase.gamehost.runtime;

/** One version of one game: what a session is started from (FR-CTX-001). */
public record ContextKey(String gameId, String version) {}
