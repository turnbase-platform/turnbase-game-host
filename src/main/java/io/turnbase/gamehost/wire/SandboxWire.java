package io.turnbase.gamehost.wire;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * Length-prefixed frames, one reply per request, over a byte pipe.
 *
 * <p>Request: {@code int id, byte op, (int length, bytes)*} with exactly {@link Op#arguments()}
 * arguments. Reply: {@code int id, byte status, int length, bytes}. The reader of a reply is the
 * trusted side and must treat every field as written by an attacker.
 */
public final class SandboxWire {

  /** Largest game jar the host sends; the guest keeps the unpacked classes on its heap. */
  public static final int MAX_JAR_BYTES = 32 * 1024 * 1024;

  /**
   * Largest reply the host reads. Above the 10 MB state limit plus its effects, below the 32 MB
   * gRPC ceiling the result must still fit into.
   */
  public static final int MAX_REPLY_BYTES = 24 * 1024 * 1024;

  private SandboxWire() {}

  /** What the host asks the guest to do; the order is the wire value. */
  public enum Op {
    LOAD(1),
    CREATE_SESSION(4),
    RESTORE_SESSION(2),
    ACTION(4),
    PLAYER_JOINED(3),
    PLAYER_LEFT(4),
    RESYNC(4);

    private final int arguments;

    Op(int arguments) {
      this.arguments = arguments;
    }

    public int arguments() {
      return arguments;
    }
  }

  /** How the call ended; the order is the wire value. */
  public enum Status {
    OK,
    CODE_LOAD_ERROR,
    UNEXPECTED_ERROR
  }

  /** One decoded request, guest side. */
  public record Request(int id, Op op, byte[][] arguments) {
    public String text(int index) {
      return new String(arguments[index], StandardCharsets.UTF_8);
    }
  }

  /** One decoded reply, host side. */
  public record Reply(Status status, String text) {}

  /** The guest sent bytes that are not a valid reply to the request it was given. */
  public static final class MalformedReplyException extends IOException {
    private static final long serialVersionUID = 1L;

    public MalformedReplyException(String message) {
      super(message);
    }
  }

  public static void writeRequest(DataOutputStream out, int id, Op op, byte[]... arguments)
      throws IOException {
    if (arguments.length != op.arguments()) {
      throw new IllegalArgumentException(op + " takes " + op.arguments() + " arguments");
    }
    out.writeInt(id);
    out.writeByte(op.ordinal());
    for (byte[] argument : arguments) {
      out.writeInt(argument.length);
      out.write(argument);
    }
    out.flush();
  }

  public static Request readRequest(DataInputStream in) throws IOException {
    int id = in.readInt();
    Op op = Op.values()[in.readUnsignedByte()];
    byte[][] arguments = new byte[op.arguments()][];
    for (int i = 0; i < arguments.length; i++) {
      arguments[i] = readExactly(in, in.readInt());
    }
    return new Request(id, op, arguments);
  }

  public static void writeReply(DataOutputStream out, int id, Status status, String text)
      throws IOException {
    byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
    out.writeInt(id);
    out.writeByte(status.ordinal());
    out.writeInt(bytes.length);
    out.write(bytes);
    out.flush();
  }

  /**
   * @throws MalformedReplyException if any field is out of range or answers another request
   * @throws EOFException if the guest is gone
   */
  public static Reply readReply(DataInputStream in, int expectedId, int maxBytes)
      throws IOException {
    int id = in.readInt();
    int status = in.readUnsignedByte();
    int length = in.readInt();
    if (id != expectedId) {
      throw new MalformedReplyException("reply does not match the request");
    }
    if (status >= Status.values().length) {
      throw new MalformedReplyException("unknown reply status " + status);
    }
    if (length < 0 || length > maxBytes) {
      throw new MalformedReplyException("reply length " + length + " is outside 0.." + maxBytes);
    }
    return new Reply(
        Status.values()[status], new String(readExactly(in, length), StandardCharsets.UTF_8));
  }

  /** {@code readNBytes} grows its buffer as bytes arrive, so a claimed length allocates nothing. */
  private static byte[] readExactly(DataInputStream in, int length) throws IOException {
    byte[] bytes = in.readNBytes(length);
    if (bytes.length != length) {
      throw new EOFException("pipe closed after " + bytes.length + " of " + length + " bytes");
    }
    return bytes;
  }
}
