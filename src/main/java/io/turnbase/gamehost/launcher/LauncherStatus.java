package io.turnbase.gamehost.launcher;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * What the launcher tells about its sandboxes, as measured from outside them. Written to whoever
 * connects to the status socket; nothing is read from there. One line per fact, then {@code end},
 * so that a broken-off answer is not taken for a whole one.
 *
 * @param died the most recent sandboxes that ended without being told to, oldest first
 */
public record LauncherStatus(List<Live> live, List<Died> died) {

  /** Memory and processor time of everything in the sandbox's cgroup, gVisor included. */
  public record Live(String id, long memoryBytes, long cpuMicros) {}

  /**
   * @param reason {@code forbidden-syscall}, {@code limit-exceeded}, {@code exit-N} or {@code
   *     cut-off}
   * @param call the name of the forbidden system call, {@code -} for any other reason
   */
  public record Died(String id, String reason, String call) {}

  private static final Pattern ID = Pattern.compile(Sandbox.ID_PATTERN);
  private static final Pattern WORD = Pattern.compile("[a-z0-9_-]{1,40}");

  /** Whether {@code text} is an id as the launcher gives them. */
  public static boolean isId(String text) {
    return ID.matcher(text).matches();
  }

  /** How many bytes of a connection to the launcher are the sandbox's id. */
  public static int idLength() {
    return Sandbox.ID_LENGTH;
  }

  public String format() {
    StringBuilder text = new StringBuilder();
    for (Live one : live) {
      text.append("live %s %d %d\n".formatted(one.id(), one.memoryBytes(), one.cpuMicros()));
    }
    for (Died one : died) {
      text.append("died %s %s %s\n".formatted(one.id(), one.reason(), one.call()));
    }
    return text.append("end\n").toString();
  }

  public static LauncherStatus parse(String text) throws IOException {
    if (!text.equals("end\n") && !text.endsWith("\nend\n")) {
      throw new IOException("the launcher's status is incomplete");
    }
    List<Live> live = new ArrayList<>();
    List<Died> died = new ArrayList<>();
    for (String line : text.substring(0, text.length() - "end\n".length()).lines().toList()) {
      String[] word = line.split(" ", -1);
      if (word.length != 4 || !isId(word[1])) {
        throw new IOException("not a line of the launcher's status");
      }
      switch (word[0]) {
        case "live" -> live.add(new Live(word[1], number(word[2]), number(word[3])));
        case "died" -> died.add(new Died(word[1], word(word[2]), word(word[3])));
        default -> throw new IOException("not a line of the launcher's status");
      }
    }
    return new LauncherStatus(List.copyOf(live), List.copyOf(died));
  }

  private static long number(String text) throws IOException {
    try {
      return Long.parseUnsignedLong(text);
    } catch (NumberFormatException e) {
      throw new IOException("not a number in the launcher's status", e);
    }
  }

  private static String word(String text) throws IOException {
    if (!WORD.matcher(text).matches()) {
      throw new IOException("not a word in the launcher's status");
    }
    return text;
  }
}
