package io.turnbase.gamehost.dispatch;

import io.turnbase.gamehost.runtime.ContextKey;
import java.util.List;
import java.util.stream.LongStream;
import org.jspecify.annotations.Nullable;

/**
 * The Redis-persisted {@code session:{sessionId}} record (game-host-internals.md §8.1/§13).
 *
 * @param skippedSequences the newest sequences below {@code lastAppliedSequence} that were never
 *     applied, in order. Without them an input that a later one overtook looks like a replay.
 */
record SessionRecord(
    ContextKey contextKey,
    String entryPointFqcn,
    String stateJson,
    long lastAppliedSequence,
    Outcome lastOutcome,
    String lastEffectsJson,
    @Nullable String lastFailureKind,
    @Nullable String lastFailureMessage,
    List<Long> skippedSequences) {

  /** Lost actions leave gaps too, so the list is bounded; what falls off it reads as a replay. */
  static final int MAX_SKIPPED = 64;

  SessionRecord {
    skippedSequences = List.copyOf(skippedSequences);
  }

  /** What {@link #skippedSequences} becomes when {@code sequence} is applied next. */
  List<Long> skippedAfter(long sequence) {
    long firstNew = Math.max(lastAppliedSequence + 1, sequence - MAX_SKIPPED);
    List<Long> all =
        LongStream.concat(
                skippedSequences.stream().mapToLong(Long::longValue),
                LongStream.range(firstNew, sequence))
            .boxed()
            .toList();
    return all.subList(Math.max(0, all.size() - MAX_SKIPPED), all.size());
  }

  enum Outcome {
    OK,
    FAILED
  }
}
