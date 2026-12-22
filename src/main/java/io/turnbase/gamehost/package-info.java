/**
 * TurnBase Game Host — application root. Runs Java game backends, in an Espresso guest context or a
 * gVisor sandbox (ADR-0023), and speaks gRPC to the Platform Monolith. Spring Modulith does not
 * apply here (CLAUDE.md); this is one bounded service, not a feature-partitioned monolith.
 */
@NullMarked
package io.turnbase.gamehost;

import org.jspecify.annotations.NullMarked;
