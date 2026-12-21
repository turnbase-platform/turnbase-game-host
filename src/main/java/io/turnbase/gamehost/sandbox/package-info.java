/**
 * Runs each room's game in a sandboxed process of its own. This side holds one pipe per room and
 * treats everything that comes out of it as hostile; only the launcher can create sandboxes.
 */
@NullMarked
package io.turnbase.gamehost.sandbox;

import org.jspecify.annotations.NullMarked;
