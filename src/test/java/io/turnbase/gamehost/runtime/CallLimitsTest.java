package io.turnbase.gamehost.runtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import java.time.Duration;
import org.junit.jupiter.api.Test;

class CallLimitsTest {

  private final CallLimits limits = new CallLimits(Duration.ofSeconds(5), Duration.ofSeconds(1), 1);

  @Test
  void aSlowCallNeedsAPlaceAndGivesItBackOnce() {
    CallLimits.Call first = limits.begin();
    CallLimits.Call second = limits.begin();
    assertThat(limits.slowCalls()).isZero();

    assertThat(first.mayGoOn()).isTrue();
    assertThat(first.mayGoOn()).isTrue();
    assertThat(second.mayGoOn()).isFalse();
    assertThat(limits.slowCalls()).isEqualTo(1);

    second.close();
    assertThat(limits.slowCalls()).isEqualTo(1);
    first.close();
    first.close();
    assertThat(limits.slowCalls()).isZero();
  }

  /** The timer may fire while the reply is being read. */
  @Test
  void aCallThatIsOverTakesNoPlace() {
    CallLimits.Call call = limits.begin();
    call.close();

    assertThat(call.mayGoOn()).isTrue();
    assertThat(limits.slowCalls()).isZero();
  }

  @Test
  void withoutAnyPlaceNoGameCouldEverBeSlow() {
    assertThatIllegalArgumentException()
        .isThrownBy(() -> new CallLimits(Duration.ofSeconds(5), Duration.ofSeconds(1), 0));
  }
}
