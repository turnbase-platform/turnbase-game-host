package io.turnbase.gamehost.sandbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.turnbase.gamehost.bridge.fixture.CountState;
import io.turnbase.gamehost.bridge.fixture.CountingGame;
import io.turnbase.gamehost.runtime.CallLimits;
import io.turnbase.gamehost.runtime.ContextKey;
import io.turnbase.gamehost.runtime.GameRuntimeUnavailableException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The platform stops placing rooms at the number the launcher is given, so every room below it must
 * get a sandbox however many are kept waiting.
 */
class LauncherCapacityIT {

  private static final ContextKey KEY = new ContextKey("counting", "1.0.0");

  @Test
  void sandboxesKeptWaitingTakeNoPlaceFromARoom(@TempDir Path directory) throws IOException {
    Path jar =
        Files.write(
            directory.resolve("game.jar"), TestJars.of(CountingGame.class, CountState.class));
    CallLimits limits = new CallLimits(Duration.ofSeconds(3), Duration.ofSeconds(1), 2);
    try (SandboxStack stack = new SandboxStack(1, 2);
        SandboxGameRuntime runtime = stack.newRuntime(limits)) {
      for (String room : new String[] {"room-1", "room-2"}) {
        Awaitility.await()
            .atMost(Duration.ofSeconds(20))
            .untilAsserted(
                () -> assertThat(stack.traces()).hasSizeGreaterThan(runtime.activeSessionCount()));
        runtime.bridge(room, KEY, jar);
        runtime.sessionStarted(room, KEY);
      }

      // The place of the waiting sandbox is still there; after it, there is none.
      runtime.bridge("room-3", KEY, jar);
      assertThatThrownBy(() -> runtime.bridge("room-4", KEY, jar))
          .isInstanceOf(GameRuntimeUnavailableException.class);
    }
  }
}
