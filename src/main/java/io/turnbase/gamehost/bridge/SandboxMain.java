package io.turnbase.gamehost.bridge;

import io.turnbase.gamehost.wire.SandboxWire;
import io.turnbase.gamehost.wire.SandboxWire.Request;
import io.turnbase.gamehost.wire.SandboxWire.Status;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;

/**
 * The process inside one sandbox: boots, warms up, then answers the Game Host's calls on standard
 * input and output for one game and one room until the pipe closes.
 *
 * <p>Nothing here is a security control. The game shares this JVM and can reach every object and
 * file descriptor in it, so the Game Host trusts none of the bytes this process writes.
 */
public final class SandboxMain {

  private static final String WARMUP_SESSION = "warm-up";
  private static final String WARMUP_PLAYER =
      "{\"playerId\":\"00000000-0000-0000-0000-000000000001\",\"displayName\":\"warm-up\","
          + "\"teamId\":\"00000000-0000-0000-0000-000000000002\"}";

  private SandboxMain() {}

  /** With {@code --train}, exits after the warm-up: the run that records the class-data archive. */
  public static void main(String[] args) throws IOException {
    InputStream in = new FileInputStream(FileDescriptor.in);
    OutputStream out = new FileOutputStream(FileDescriptor.out);
    System.setIn(InputStream.nullInputStream());
    System.setOut(new PrintStream(OutputStream.nullOutputStream(), false));

    warmUp();
    if (args.length > 0 && args[0].equals("--train")) {
      return;
    }
    System.setErr(new PrintStream(OutputStream.nullOutputStream(), false));
    serve(in, out);
    // A thread the game started must not keep the sandbox alive once the room is gone.
    Runtime.getRuntime().halt(0);
  }

  static void serve(InputStream rawIn, OutputStream rawOut) throws IOException {
    DataInputStream in = new DataInputStream(new BufferedInputStream(rawIn, 1 << 16));
    DataOutputStream out = new DataOutputStream(new BufferedOutputStream(rawOut, 1 << 16));
    GameEntrypoint entrypoint = new GameEntrypoint();
    while (true) {
      Request request;
      try {
        request = SandboxWire.readRequest(in);
      } catch (EOFException e) {
        return;
      }
      Status status = Status.OK;
      String text;
      try {
        if (request.op() == SandboxWire.Op.LOAD) {
          entrypoint =
              new GameEntrypoint(
                  new InMemoryGameLoader(
                      request.arguments()[0], SandboxMain.class.getClassLoader()));
          text = "";
        } else {
          text = call(entrypoint, request);
        }
      } catch (CodeLoadException | LinkageError e) {
        status = Status.CODE_LOAD_ERROR;
        text = e.toString();
      } catch (Exception | StackOverflowError | AssertionError e) {
        status = Status.UNEXPECTED_ERROR;
        text = e.toString();
      }
      SandboxWire.writeReply(out, request.id(), status, text);
    }
  }

  private static String call(GameEntrypoint entrypoint, Request r) {
    return switch (r.op()) {
      case CREATE_SESSION -> entrypoint.createSession(r.text(0), r.text(1), r.text(2), r.text(3));
      case RESTORE_SESSION -> {
        entrypoint.restoreSession(r.text(0), r.text(1));
        yield "";
      }
      case ACTION -> entrypoint.processAction(r.text(0), r.text(1), r.text(2), r.text(3));
      case PLAYER_JOINED -> entrypoint.processPlayerJoined(r.text(0), r.text(1), r.text(2));
      case PLAYER_LEFT -> entrypoint.processPlayerLeft(r.text(0), r.text(1), r.text(2), r.text(3));
      case RESYNC -> entrypoint.resync(r.text(0), r.text(1), r.text(2), r.text(3));
      case LOAD -> throw new IllegalStateException("LOAD is handled by the caller");
    };
  }

  /** Runs every call path once, so its classes are loaded (or archived) before a game arrives. */
  private static void warmUp() {
    GameEntrypoint entrypoint = new GameEntrypoint();
    entrypoint.createSession(WARMUP_SESSION, WarmupGame.class.getName(), "[]", "{}");
    String state = "{\"count\":0}";
    entrypoint.processAction(WARMUP_SESSION, state, WARMUP_PLAYER, "{\"by\":1}");
    entrypoint.processAction(WARMUP_SESSION, state, WARMUP_PLAYER, "{\"by\":2}");
    entrypoint.resync(WARMUP_SESSION, state, "null", "SPECTATOR");
  }
}
