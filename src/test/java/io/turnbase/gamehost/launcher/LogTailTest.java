package io.turnbase.gamehost.launcher;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class LogTailTest {

  private final LogTail log = new LogTail(400);

  private static String killed(int call) {
    return "D1223 10:11:12.123456       1 task_syscall.go:240] [   1:  14] Syscall "
        + call
        + ": killed by seccomp (process)\n";
  }

  private void write(String text) {
    log.drain(new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8)));
  }

  @Test
  void namesTheCallTheSandboxWasKilledFor() {
    write("D1223 10:11:12.123456       1 other.go:1] something\n" + killed(59) + "more\n");
    assertThat(log.forbiddenCall()).isEqualTo("execve");
  }

  @Test
  void theLastOneCountsHoweverMuchCameBeforeIt() {
    for (int i = 0; i < 100; i++) {
      write("x".repeat(i) + "\n" + killed(101));
      write(killed(56));
      assertThat(log.forbiddenCall()).isEqualTo("clone");
    }
  }

  @Test
  void oneWriteLargerThanWhatIsKeptLeavesItsEnd() {
    write("y".repeat(20_000) + "\n" + killed(59));
    assertThat(log.forbiddenCall()).isEqualTo("execve");
  }

  @Test
  void isUnknownWhenTheLogDoesNotSay() {
    assertThat(log.forbiddenCall()).isEqualTo("unknown");
    write(killed(4000));
    assertThat(log.forbiddenCall()).isEqualTo("unknown");
  }

  /** Text of the game inside a line of gVisor's is not a line of gVisor's. */
  @Test
  void aQuotedLineIsNotTheLine() {
    write("D1223 10:11:12.123456       1 vfs.go:1] open \"" + killed(59).strip() + "\"\n");
    assertThat(log.forbiddenCall()).isEqualTo("unknown");
  }

  @Test
  void everyCallTheSpecificationKillsForHasAName() throws IOException {
    JsonNode spec = JsonMapper.shared().readTree(Files.readString(Path.of("sandbox/sandbox.json")));
    Set<String> killing = new HashSet<>();
    for (JsonNode rule : spec.at("/linux/seccomp/syscalls")) {
      if (rule.get("action").asString().equals("SCMP_ACT_KILL_PROCESS")) {
        rule.get("names").forEach(name -> killing.add(name.asString()));
      }
    }
    assertThat(LogTail.CALLS.values()).containsExactlyInAnyOrderElementsOf(killing);
  }
}
