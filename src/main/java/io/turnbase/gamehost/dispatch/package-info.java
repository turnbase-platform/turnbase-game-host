/**
 * Dispatches the four {@code GameHostService} RPCs (game-host-internals.md §9) against the
 * configured {@code io.turnbase.gamehost.runtime.GameRuntime} and the Redis-backed {@code
 * session:{sessionId}} record (§8.1/§13).
 */
@NullMarked
package io.turnbase.gamehost.dispatch;

import org.jspecify.annotations.NullMarked;
