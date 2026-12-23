package io.turnbase.gamehost.sandbox;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.turnbase.gamehost.launcher.LauncherStatus;
import io.turnbase.gamehost.launcher.LauncherStatus.Died;
import io.turnbase.gamehost.launcher.LauncherStatus.Live;
import io.turnbase.gamehost.runtime.ContextKey;
import java.io.IOException;
import java.util.List;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

class SandboxMonitorTest {

  private static final ContextKey KEY = new ContextKey("chess", "2.0.0");

  private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
  private @Nullable LauncherStatus status;
  private final SandboxMonitor monitor = new SandboxMonitor(this::read, meters);

  private LauncherStatus read() throws IOException {
    if (status == null) {
      throw new IOException("no launcher");
    }
    return status;
  }

  private void look(List<Live> live, List<Died> died) {
    status = new LauncherStatus(live, died);
    monitor.look();
  }

  @Test
  void aSandboxIsMeasuredUnderTheGameItGets() {
    look(List.of(new Live("s1", 50, 1_000_000)), List.of());
    assertThat(memoryOf("none")).isEqualTo(50);

    monitor.joined("s1", "room", KEY);
    look(List.of(new Live("s1", 80, 2_500_000)), List.of());

    assertThat(memoryOf("chess")).isEqualTo(80);
    assertThat(meters.get("turnbase.sandbox.cpu").tag("sandbox", "s1").functionCounter().count())
        .isEqualTo(2.5);
    assertThat(meters.find("turnbase.sandbox.memory").gauges()).hasSize(1);
  }

  @Test
  void theMeasurementsOfASandboxEndWithIt() {
    look(List.of(new Live("s1", 50, 1)), List.of());
    look(List.of(), List.of());

    assertThat(meters.find("turnbase.sandbox.memory").gauges()).isEmpty();
    assertThat(meters.find("turnbase.sandbox.cpu").functionCounters()).isEmpty();
  }

  /** The launcher goes on listing a death for a long time. */
  @Test
  void aDeathIsCountedOnceForItsGame() {
    monitor.joined("s1", "room", KEY);
    monitor.closed("s1");
    List<Died> died = List.of(new Died("s1", "forbidden-syscall", "execve"));

    look(List.of(), died);
    look(List.of(), died);

    assertThat(deaths("forbidden-syscall", "execve")).isEqualTo(1);
  }

  @Test
  void aSandboxThatIsStillDyingIsNotForgotten() {
    monitor.joined("s1", "room", KEY);
    monitor.closed("s1");
    look(List.of(new Live("s1", 1, 1)), List.of());
    look(List.of(), List.of(new Died("s1", "limit-exceeded", "-")));

    assertThat(deaths("limit-exceeded", "-")).isEqualTo(1);
  }

  @Test
  void aRoomThatEndedInOrderIsForgottenAndNotCounted() {
    monitor.joined("s1", "room", KEY);
    monitor.closed("s1");
    look(List.of(), List.of());
    look(List.of(), List.of(new Died("s1", "cut-off", "-")));

    assertThat(meters.find("turnbase.sandbox.died").counters()).isEmpty();
  }

  /** Otherwise a game could make a new series with each of 256 exit codes. */
  @Test
  void theExitCodeAGameChoosesIsNotATag() {
    for (int code = 0; code < 256; code++) {
      monitor.joined("s" + code, "room", KEY);
      look(List.of(), List.of(new Died("s" + code, "exit-" + code, "-")));
    }

    assertThat(meters.find("turnbase.sandbox.died").counters()).hasSize(2);
    assertThat(deaths("heap-full", "-")).isEqualTo(1);
    assertThat(deaths("exited", "-")).isEqualTo(255);
  }

  @Test
  void itShowsWhenTheLauncherCannotBeAsked() {
    look(List.of(new Live("s1", 50, 1)), List.of());
    assertThat(watched()).isEqualTo(1);

    status = null;
    monitor.look();

    assertThat(watched()).isZero();
    assertThat(meters.find("turnbase.sandbox.memory").gauges()).isEmpty();
  }

  private double watched() {
    return meters.get("turnbase.sandbox.watched").gauge().value();
  }

  private double memoryOf(String game) {
    return meters.get("turnbase.sandbox.memory").tag("gameId", game).gauge().value();
  }

  private double deaths(String reason, String call) {
    Counter counter =
        meters
            .find("turnbase.sandbox.died")
            .tags("gameId", "chess", "gameVersion", "2.0.0", "reason", reason, "call", call)
            .counter();
    return counter == null ? 0 : counter.count();
  }
}
