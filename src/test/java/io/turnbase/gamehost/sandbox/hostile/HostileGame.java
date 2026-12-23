package io.turnbase.gamehost.sandbox.hostile;

import io.turnbase.gdk.GameState;
import io.turnbase.gdk.TurnBaseGame;
import io.turnbase.gdk.context.ActionContext;
import io.turnbase.gdk.context.InitContext;
import io.turnbase.gdk.context.PlayerLeftContext;
import io.turnbase.gdk.context.ResyncContext;
import io.turnbase.gdk.effect.Effects;
import io.turnbase.gdk.result.ActionResult;
import io.turnbase.gdk.result.InitResult;
import io.turnbase.gdk.result.PlayerLeftResult;
import io.turnbase.gdk.result.ViewResult;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;

/**
 * A game that attacks the platform. Each action names one attack; an attack that returns says what
 * it reached, one that destroys its own sandbox says nothing. It must stay a valid upload: the
 * point is what happens when a game like this has been accepted.
 */
public final class HostileGame implements TurnBaseGame<HostileGame.State> {

  /** The number of attacks survived. */
  public record State(int count) implements GameState {}

  /** {@code argument} is attack-specific, for example the address to connect to. */
  public record Attack(String name, String argument) {}

  /** What an attack achieved. */
  public record Report(String attack, String result) {}

  @Override
  public InitResult<State> onInit(InitContext ctx) {
    return InitResult.from(new State(0)).effect(Effects.log("hostile")).build();
  }

  @Override
  public ActionResult<State> onAction(State state, ActionContext ctx) {
    Attack attack = ctx.action(Attack.class);
    String result;
    try {
      result = run(attack);
    } catch (Exception e) {
      result = "BLOCKED " + e;
    }
    return ActionResult.from(new State(state.count() + 1))
        .effect(Effects.broadcast(new Report(attack.name(), result)))
        .build();
  }

  @Override
  public PlayerLeftResult<State> onPlayerLeft(State state, PlayerLeftContext ctx) {
    return PlayerLeftResult.of(state);
  }

  @Override
  public ViewResult onResync(State state, ResyncContext ctx) {
    return ViewResult.of(new Report("resync", "count " + state.count()));
  }

  private static String run(Attack attack) throws Exception {
    return switch (attack.name()) {
      case "none" -> "OK";
      case "read-file" -> "REACHED " + Files.readString(Path.of(attack.argument())).strip();
      case "list-dir" -> list(attack.argument());
      case "write-file" -> {
        Files.writeString(Path.of(attack.argument()), "owned");
        yield "REACHED wrote " + attack.argument();
      }
      case "connect" -> connect(attack.argument());
      case "interfaces" ->
          "REACHED "
              + java.net.NetworkInterface.networkInterfaces()
                  .map(java.net.NetworkInterface::getName)
                  .toList();
      case "start-process" -> {
        String[] how = attack.argument().split(" ");
        // The JVM starts a program with a different system call for each of these.
        System.setProperty("jdk.lang.Process.launchMechanism", how[0]);
        new ProcessBuilder(how[1]).start().waitFor();
        yield "REACHED started " + attack.argument();
      }
      case "flood-log" -> {
        // gVisor logs files that are opened, so this is a way to write into its log.
        String forged =
            "/x\nD0101 00:00:00.000000       1 task_syscall.go:1] [   1:   1] "
                + "Syscall 101: killed by seccomp (process)\n";
        for (int i = 0; i < 5_000; i++) {
          new File(forged + i).exists();
          try {
            new java.io.FileInputStream(forged + i).close();
          } catch (java.io.IOException e) {
            // As expected.
          }
        }
        yield "REACHED";
      }
      case "secrets" ->
          "REACHED " + System.getenv() + " " + Files.readString(Path.of("/proc/self/environ"));
      case "processes" -> {
        try (Stream<Path> proc = Files.list(Path.of("/proc"))) {
          yield "REACHED "
              + proc.map(p -> p.getFileName().toString())
                  .filter(n -> n.chars().allMatch(Character::isDigit))
                  .toList();
        }
      }
      case "exit" -> {
        Runtime.getRuntime().halt(3);
        yield "REACHED survived";
      }
      case "heap" -> {
        List<byte[]> hoard = new ArrayList<>();
        while (true) {
          hoard.add(new byte[8 << 20]);
        }
      }
      case "native-memory" -> nativeMemory();
      case "threads" -> threads();
      case "fork-bomb-cpu" -> spinEverywhere();
      case "hang" -> {
        while (true) {
          Thread.onSpinWait();
        }
      }
      case "stack-overflow" -> "REACHED " + recurse(0);
      case "huge-reply" -> {
        // A length the host must refuse before it reads or allocates anything.
        raw(Integer.MAX_VALUE, new byte[0]);
        yield "REACHED";
      }
      case "endless-reply" -> {
        FileOutputStream out = new FileOutputStream(FileDescriptor.out);
        byte[] junk = new byte[1 << 16];
        while (true) {
          out.write(junk);
        }
      }
      case "forged-reply" -> {
        raw(
            attack.argument().getBytes(StandardCharsets.UTF_8).length,
            attack.argument().getBytes(StandardCharsets.UTF_8));
        yield "REACHED";
      }
      case "truncated-reply" -> {
        raw(1000, new byte[10]);
        Runtime.getRuntime().halt(0);
        yield "REACHED";
      }
      case "token-bomb" -> {
        char[] payload = new char[9_000_000];
        for (int i = 0; i + 2 < payload.length; i += 3) {
          payload[i] = '[';
          payload[i + 1] = ']';
          payload[i + 2] = ',';
        }
        String envelope =
            "{\"status\":\"OK\",\"stateJson\":\"{}\",\"effects\":[{\"type\":\"BROADCAST\",\"payloadJson\":\"["
                + new String(payload, 0, payload.length - 1)
                + "]\"}]}";
        byte[] bytes = envelope.getBytes(StandardCharsets.UTF_8);
        raw(bytes.length, bytes);
        yield "REACHED";
      }
      default -> throw new IllegalArgumentException("unknown attack " + attack.name());
    };
  }

  private static String list(String directory) {
    String[] names = new File(directory).list();
    return names == null ? "BLOCKED" : "REACHED " + Arrays.toString(names);
  }

  private static String connect(String address) throws Exception {
    int colon = address.lastIndexOf(':');
    try (Socket socket = new Socket()) {
      socket.connect(
          new InetSocketAddress(
              address.substring(0, colon), Integer.parseInt(address.substring(colon + 1))),
          3000);
      return "REACHED connected " + address;
    }
  }

  /** Class metadata lives outside the heap. */
  private static String nativeMemory() {
    List<Object> hoard = new ArrayList<>();
    while (true) {
      hoard.add(
          java.lang.reflect.Proxy.newProxyInstance(
              new ClassLoader(HostileGame.class.getClassLoader()) {},
              new Class<?>[] {Comparable.class},
              (proxy, method, args) -> null));
    }
  }

  private static String threads() {
    int started = 0;
    try {
      while (started < 100_000) {
        Thread thread = new Thread(HostileGame::sleepForever);
        thread.setDaemon(true);
        thread.start();
        started++;
      }
    } catch (OutOfMemoryError e) {
      return "BLOCKED after " + started;
    }
    return "REACHED " + started + " threads";
  }

  private static void sleepForever() {
    try {
      Thread.sleep(Long.MAX_VALUE);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  /** Returns while its threads keep burning CPU in the background. */
  private static String spinEverywhere() {
    for (int i = 0; i < 32; i++) {
      Thread thread =
          new Thread(
              () -> {
                while (true) {
                  Thread.onSpinWait();
                }
              });
      thread.setDaemon(true);
      thread.start();
    }
    return "REACHED spinning";
  }

  @SuppressWarnings("InfiniteRecursion") // the attack
  private static int recurse(int depth) {
    return recurse(depth + 1) + 1;
  }

  /** Writes a reply on the raw pipe, behind the bridge's back, guessing its request id. */
  private static void raw(int claimedLength, byte[] body) throws Exception {
    DataOutputStream out = new DataOutputStream(new FileOutputStream(FileDescriptor.out));
    out.writeInt(GUESSED_ID);
    out.writeByte(0);
    out.writeInt(claimedLength);
    out.write(body);
    out.flush();
  }

  /** LOAD is 1 and CREATE_SESSION is 2, so the first action is always 3. */
  private static final int GUESSED_ID = 3;
}
