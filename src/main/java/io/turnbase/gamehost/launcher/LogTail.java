package io.turnbase.gamehost.launcher;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The end of one sandbox's gVisor log, kept only to name the call a sandbox was killed for: gVisor
 * says that nowhere else. A game can make gVisor log without end, so the log goes through memory of
 * a fixed size and is looked at once, after the sandbox has died.
 *
 * <p>That the sandbox was killed for a forbidden call is known from its exit status, not from here.
 * The log holds text the game influences, so at worst a call is misnamed.
 */
final class LogTail {

  /** The calls sandbox.json kills for, by their x86-64 number. */
  static final Map<Integer, String> CALLS =
      Map.ofEntries(
          Map.entry(56, "clone"),
          Map.entry(57, "fork"),
          Map.entry(58, "vfork"),
          Map.entry(59, "execve"),
          Map.entry(101, "ptrace"),
          Map.entry(155, "pivot_root"),
          Map.entry(161, "chroot"),
          Map.entry(165, "mount"),
          Map.entry(166, "umount2"),
          Map.entry(272, "unshare"),
          Map.entry(308, "setns"),
          Map.entry(310, "process_vm_readv"),
          Map.entry(311, "process_vm_writev"),
          Map.entry(319, "memfd_create"),
          Map.entry(322, "execveat"),
          Map.entry(425, "io_uring_setup"));

  static final String UNKNOWN_CALL = "unknown";

  private static final Pattern KILLED =
      Pattern.compile(
          "^D\\d{4} .* task_syscall\\.go:\\d+\\] \\[ *\\d+: *\\d+\\] "
              + "Syscall (\\d{1,4}): killed by seccomp \\(process\\)$",
          Pattern.MULTILINE);

  private final byte[] ring;
  private long written;

  LogTail(int capacity) {
    this.ring = new byte[capacity];
  }

  /** Reads until the log ends. gVisor waits when nobody does, so this must go on. */
  void drain(InputStream log) {
    byte[] buffer = new byte[1 << 14];
    try (log) {
      for (int read = log.read(buffer); read >= 0; read = log.read(buffer)) {
        append(buffer, read);
      }
    } catch (IOException e) {
      // The sandbox is gone; what was read is kept.
    }
  }

  synchronized void append(byte[] bytes, int length) {
    int from = Math.max(0, length - ring.length);
    int position = (int) ((written + from) % ring.length);
    int first = Math.min(length - from, ring.length - position);
    System.arraycopy(bytes, from, ring, position, first);
    System.arraycopy(bytes, from + first, ring, 0, length - from - first);
    written += length;
  }

  private synchronized String text() {
    if (written <= ring.length) {
      return new String(ring, 0, (int) written, StandardCharsets.ISO_8859_1);
    }
    int start = (int) (written % ring.length);
    return new String(ring, start, ring.length - start, StandardCharsets.ISO_8859_1)
        + new String(ring, 0, start, StandardCharsets.ISO_8859_1);
  }

  /** The last call gVisor says it killed for. */
  String forbiddenCall() {
    String call = UNKNOWN_CALL;
    for (Matcher line = KILLED.matcher(text()); line.find(); ) {
      call = CALLS.getOrDefault(Integer.valueOf(line.group(1)), UNKNOWN_CALL);
    }
    return call;
  }
}
