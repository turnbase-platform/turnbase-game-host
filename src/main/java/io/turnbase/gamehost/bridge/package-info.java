/**
 * The guest bridge (game-host-internals.md §3): runs next to the game's own classes inside a
 * sandbox, never in the Game Host's own JVM, and the host must never import it. {@link
 * io.turnbase.gamehost.bridge.SandboxMain} reads the host's requests from a pipe and answers them
 * through {@link io.turnbase.gamehost.bridge.GameEntrypoint} (ADR-0023).
 */
@NullMarked
package io.turnbase.gamehost.bridge;

import org.jspecify.annotations.NullMarked;
