package io.turnbase.gamehost.launcher;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIOException;

import io.turnbase.gamehost.launcher.LauncherStatus.Died;
import io.turnbase.gamehost.launcher.LauncherStatus.Live;
import java.io.IOException;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class LauncherStatusTest {

  private static final String ID = "s01234567-89ab-cdef-0123-456789abcdef";

  @Test
  void whatIsWrittenIsWhatIsRead() throws IOException {
    LauncherStatus status =
        new LauncherStatus(
            List.of(new Live(ID, 85_000_000, 1_200_000)),
            List.of(new Died(ID, "forbidden-syscall", "execve"), new Died(ID, "exit-3", "-")));
    LauncherStatus nothing = new LauncherStatus(List.of(), List.of());

    assertThat(LauncherStatus.parse(status.format())).isEqualTo(status);
    assertThat(LauncherStatus.parse(nothing.format())).isEqualTo(nothing);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "",
        "live " + ID + " 1 2\n",
        "live " + ID + " 1 2\nen",
        "live " + ID + " 1\nend\n",
        "live " + ID + " many 2\nend\n",
        "live other 1 2\nend\n",
        "died " + ID + " Some{thing} -\nend\n",
        "else " + ID + " 1 2\nend\n"
      })
  void anythingElseIsRefused(String text) {
    assertThatIOException().isThrownBy(() -> LauncherStatus.parse(text));
  }

  @Test
  void anIdHasOneForm() {
    assertThat(LauncherStatus.isId(ID)).isTrue();
    assertThat(ID).hasSize(LauncherStatus.idLength());
    assertThat(LauncherStatus.isId(ID + "/..")).isFalse();
  }
}
