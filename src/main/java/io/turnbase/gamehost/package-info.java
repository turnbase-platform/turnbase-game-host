/**
 * TurnBase Game Host — application root. Runs each game room in a gVisor sandbox of its own
 * (ADR-0023) and speaks gRPC to the Platform Monolith. Spring Modulith does not apply here
 * (CLAUDE.md); this is one bounded service, not a feature-partitioned monolith.
 */
@NullMarked
package io.turnbase.gamehost;

import org.jspecify.annotations.NullMarked;
