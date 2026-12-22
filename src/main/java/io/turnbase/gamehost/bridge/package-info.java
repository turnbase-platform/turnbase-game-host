/**
 * The guest bridge (game-host-internals.md §3.2/§3.6): runs next to the game's own classes on the
 * shaded {@code guest-bridge} classpath, never on the host JVM, and the host must never import it.
 *
 * <p>In an Espresso context the host shim ({@code io.turnbase.gamehost.shim}) calls {@link
 * io.turnbase.gamehost.bridge.GameEntrypoint}'s String/primitive methods across the polyglot
 * boundary. In a gVisor sandbox {@link io.turnbase.gamehost.bridge.SandboxMain} calls the same
 * methods for requests that arrive over a pipe (ADR-0023).
 */
@NullMarked
package io.turnbase.gamehost.bridge;

import org.jspecify.annotations.NullMarked;
