package io.turnbase.gamehost.dispatch;

import static org.assertj.core.api.Assertions.assertThat;

import io.turnbase.gamehost.runtime.ContextKey;
import java.util.List;
import org.junit.jupiter.api.Test;

class SessionRecordTest {

  @Test
  void theNextSequenceSkipsNothing() {
    assertThat(record(4, List.of(2L)).skippedAfter(5)).containsExactly(2L);
  }

  @Test
  void aGapIsRemembered() {
    assertThat(record(4, List.of(2L)).skippedAfter(7)).containsExactly(2L, 5L, 6L);
  }

  @Test
  void onlyTheNewestAreKept() {
    List<Long> skipped = record(4, List.of(2L)).skippedAfter(1_000_000_000_000L);

    assertThat(skipped).hasSize(SessionRecord.MAX_SKIPPED).doesNotContain(2L);
    assertThat(skipped.getLast()).isEqualTo(999_999_999_999L);
  }

  @Test
  void aRecordWrittenBeforeTheFieldExistedStillReads() {
    String old =
        """
        {"contextKey":{"gameId":"g","version":"1"},"entryPointFqcn":"f","stateJson":"{}",
         "lastAppliedSequence":3,"lastOutcome":"OK","lastEffectsJson":"[]"}
        """;

    assertThat(SessionRecordCodec.decode(old).skippedSequences()).isEmpty();
  }

  private static SessionRecord record(long lastApplied, List<Long> skipped) {
    return new SessionRecord(
        new ContextKey("g", "1"),
        "f",
        "{}",
        lastApplied,
        SessionRecord.Outcome.OK,
        "[]",
        null,
        null,
        skipped);
  }
}
